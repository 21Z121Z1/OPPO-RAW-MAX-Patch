package com.imaging.capability.ui.components

import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import com.imaging.capability.ui.theme.CouiFonts
import com.imaging.capability.ui.theme.TypeScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.drawable.DrawableCompat
import com.imaging.capability.R
import com.imaging.capability.ui.coui.CouiBridge
import com.imaging.capability.ui.material.drawCouiGroundedBottomShadow
import com.imaging.capability.ui.theme.CouiMotion
import com.imaging.capability.ui.theme.CouiType
import com.imaging.capability.ui.theme.LocalCouiBridge
import com.imaging.capability.ui.theme.LocalCouiColors
import com.imaging.capability.ui.theme.couiColorsFromBridge

private fun Color.toArgbInt(): Int = AndroidColor.argb(
    (alpha * 255).toInt().coerceIn(0, 255),
    (red * 255).toInt().coerceIn(0, 255),
    (green * 255).toInt().coerceIn(0, 255),
    (blue * 255).toInt().coerceIn(0, 255),
)

/** Minimum arrival momentum (SourceMotion.impactIntensity) that earns a gentle landing tick. */
internal const val LANDING_HAPTIC_MIN_INTENSITY = 0.6f

/** Oplus crisp X-axis linear motor constants (COUI GRANULAR_SHORT_VIBRATE = 302, KEYBOARD_TOUCH = 301). */
private const val OPLUS_HAPTIC_GRANULAR_SHORT = 302
private const val OPLUS_HAPTIC_KEYBOARD_TOUCH = 301
@Volatile private var lastCrispHapticAtMs = 0L

/**
 * Fires a single crisp ColorOS O-Haptics mechanical tick with rate-limiting so rapid taps/slides
 * never queue overlapping waveforms or buzz continuously ("嗡嗡嗡") on the linear actuator.
 */
internal fun performCrispHaptic(view: View?, minIntervalMs: Long = 90L, light: Boolean = false): Boolean {
    if (view == null || !view.isAttachedToWindow) return false
    val now = android.os.SystemClock.uptimeMillis()
    if (now - lastCrispHapticAtMs < minIntervalMs) return false
    lastCrispHapticAtMs = now
    val oplusCode = if (light) OPLUS_HAPTIC_KEYBOARD_TOUCH else OPLUS_HAPTIC_GRANULAR_SHORT
    val ok = runCatching { view.performHapticFeedback(oplusCode) }.getOrDefault(false)
    if (!ok) {
        view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
    }
    return true
}

/**
 * Velocity-gated closing impact: slow drags and low-momentum returns stay silent, while a
 * deliberate collapse lands with one crisp mechanical tick. Callers pass the view owning the window.
 */
internal fun performLandingHaptic(view: View?, intensity: Float) {
    if (view == null || !view.isAttachedToWindow) return
    if (intensity < LANDING_HAPTIC_MIN_INTENSITY) return
    performCrispHaptic(view, minIntervalMs = 110L, light = true)
}

@Composable
fun Modifier.couiPress(
    enabled: Boolean = true,
    pressScale: Float = 0.96f,
    onClick: () -> Unit,
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed && enabled) pressScale else 1f,
        animationSpec = if (pressed) tweenSpec(130) else springSpec(),
        label = "couiPressScale",
    )
    return this
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .clickable(interactionSource = interactionSource, indication = null, enabled = enabled, onClick = onClick)
}

private fun tweenSpec(ms: Int) = androidx.compose.animation.core.tween<Float>(
    durationMillis = ms,
    easing = CouiMotion.EaseIn,
)

private fun springSpec() = androidx.compose.animation.core.spring<Float>(
    dampingRatio = 0.68f,
    stiffness = androidx.compose.animation.core.Spring.StiffnessMedium,
)

/**
 * Tracks live native `AndroidView` children mounted inside the main page (`CouiChipTabs`,
 * `CouiLinearProgress`, `CouiButton`, `CouiCard`) so `StudioRoot` pushes the exact same live
 * `android.graphics.RenderEffect` blur onto them during modal open/close & predictive-back drag
 * (Jetpack Compose `graphicsLayer { renderEffect }` does not propagate into sibling `AndroidView`s).
 */
internal class MainPageNativeBlurRegistry {
    private val views = java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())
    private var currentEffect: android.graphics.RenderEffect? = null

    fun register(v: View) {
        views.add(v)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            v.setRenderEffect(currentEffect)
        }
    }

    fun unregister(v: View) {
        views.remove(v)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            v.setRenderEffect(null)
        }
    }

    fun applyEffect(effect: android.graphics.RenderEffect?) {
        if (currentEffect === effect) return
        currentEffect = effect
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            for (v in views) {
                v.setRenderEffect(effect)
            }
        }
    }
}

internal val LocalMainPageNativeBlurRegistry =
    androidx.compose.runtime.staticCompositionLocalOf<MainPageNativeBlurRegistry?> { null }

/**
 * Genuine COUICardView with Gallery settings group-card metrics (sampled #1A1A1A on #000000, 24dp radius).
 */
@Composable
fun CouiCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 24.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LocalCouiColors.current
    val bridge = LocalCouiBridge.current
    val hostContext = LocalContext.current
    val blurRegistry = LocalMainPageNativeBlurRegistry.current
    if (bridge != null) {
        val onClickState = rememberUpdatedState(onClick)
        val contentState: State<(@Composable ColumnScope.() -> Unit)> = rememberUpdatedState(content)
        val dark = colors.isDark
        key(dark, cornerRadius.value) {
            AndroidView(
                modifier = modifier.fillMaxWidth(),
                factory = {
                    val cardBg = colors.card.toArgbInt()
                    val card = bridge.createCard(dark, cornerRadius.value, cardBg)
                    card.layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    val cv = ComposeView(hostContext).apply {
                        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                        setBackgroundColor(AndroidColor.TRANSPARENT)
                    }
                    card.tag = cv
                    card.addView(
                        cv,
                        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                    )
                    cv.setContent {
                        Column(modifier = Modifier.fillMaxWidth(), content = contentState.value)
                    }
                    blurRegistry?.register(card)
                    card
                },
                update = { card ->
                    blurRegistry?.register(card)
                    val cb = onClickState.value
                    card.isClickable = cb != null
                    card.isFocusable = cb != null
                    if (cb != null) card.setOnClickListener { onClickState.value?.invoke() }
                },
                onRelease = { card -> blurRegistry?.unregister(card) },
            )
        }
        return
    }

    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed && onClick != null) 0.98f else 1f,
        animationSpec = if (pressed) tweenSpec(130) else springSpec(),
        label = "couiCardPress",
    )
    val cardColor = colors.card
    val baseModifier = modifier
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .clip(com.imaging.capability.ui.material.SmoothRoundedCornerShape(cornerRadius))
        .background(cardColor)
    val clickableMod = if (onClick != null) {
        Modifier.clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
    } else Modifier
    Column(modifier = baseModifier.then(clickableMod), content = content)
}

@Composable
fun CouiPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fullWidth: Boolean = true,
    height: Dp = 52.dp,
) {
    CouiButtonImpl(text, onClick, modifier, enabled, fullWidth, height, type = 1)
}

@Composable
fun CouiSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fullWidth: Boolean = true,
    height: Dp = 48.dp,
    tint: Color? = null,
) {
    CouiButtonImpl(text, onClick, modifier, enabled, fullWidth, height, type = 2, tint = tint)
}

@Composable
private fun CouiButtonImpl(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    fullWidth: Boolean,
    height: Dp,
    type: Int,
    tint: Color? = null,
) {
    val colors = LocalCouiColors.current
    val bridge = LocalCouiBridge.current
    val blurRegistry = LocalMainPageNativeBlurRegistry.current
    val clickState = rememberUpdatedState(onClick)
    val enabledState = rememberUpdatedState(enabled)
    val sizeMod = modifier.then(if (fullWidth) Modifier.fillMaxWidth() else Modifier.widthIn(min = 72.dp)).height(height)

    if (bridge != null) {
        val dark = colors.isDark
        key(dark, type, fullWidth) {
            AndroidView(
                modifier = sizeMod,
                factory = {
                    bridge.createButton(dark, text, type = type) { if (enabledState.value) clickState.value() }.apply {
                        layoutParams = ViewGroup.LayoutParams(if (fullWidth) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        blurRegistry?.register(this)
                    }
                },
                update = { v ->
                    blurRegistry?.register(v)
                    if ((v as? android.widget.TextView)?.text?.toString() != text) bridge.setButtonText(v, text)
                    v.isEnabled = enabled
                    v.isClickable = enabled
                    bridge.setButtonEnabledVisual(v, type, enabled, tint?.toArgbInt(), dark)
                },
                onRelease = { v -> blurRegistry?.unregister(v) },
            )
        }
        return
    }

    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed && enabled) 0.96f else 1f,
        animationSpec = if (pressed) tweenSpec(130) else springSpec(),
        label = "btnScale",
    )
    val bg = if (type == 1) {
        if (!enabled) colors.primaryDisabled else if (pressed) Color(0xFF006CE0) else colors.primary
    } else {
        if (pressed) colors.buttonSubPress else colors.buttonSubBg
    }
    Box(
        modifier = sizeMod.graphicsLayer { scaleX = scale; scaleY = scale }.clip(RoundedCornerShape(percent = 50))
            .background(bg).clickable(interactionSource = interactionSource, indication = null, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = CouiFonts.scaledStyle(
                if (height >= 48.dp) TypeScale.buttonL else TypeScale.buttonM,
                if (height >= 48.dp) CouiType.buttonLarge else CouiType.buttonMedium,
            ),
            color = if (type == 1) colors.onPrimary else (tint ?: colors.labelPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = if (!fullWidth) Modifier.padding(horizontal = 16.dp) else Modifier,
        )
    }
}

@Composable
fun CouiSectionTitle(title: String, subtitle: String? = null, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null) {
    val colors = LocalCouiColors.current
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f, fill = false)) {
            Text(title, style = CouiType.headlineXs, color = colors.labelPrimary)
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, style = CouiType.bodyS, color = colors.labelSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (trailing != null) trailing()
    }
}

@Composable
fun CouiSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    accessible: Boolean = true,
) {
    val bridge = LocalCouiBridge.current
    val colors = LocalCouiColors.current
    val cbState = rememberUpdatedState(onCheckedChange)
    if (bridge != null) {
        val dark = colors.isDark
        key(dark) {
            Box(modifier = modifier.size(width = 56.dp, height = 36.dp), contentAlignment = Alignment.Center) {
                AndroidView(
                    modifier = Modifier,
                    factory = {
                        bridge.createSwitch(dark, checked) { v -> cbState.value(v) }.apply {
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                            importantForAccessibility = if (accessible) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                            else View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                    },
                    update = { v ->
                        v.isEnabled = enabled
                        v.importantForAccessibility = if (accessible) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                        else View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        bridge.setSwitchChecked(v, checked)
                    },
                )
            }
        }
        return
    }
    val trackColor by androidx.compose.animation.animateColorAsState(
        if (checked) colors.primary else if (colors.isDark) Color(0x33FFFFFF) else Color(0x24000000),
    )
    val thumbOffset by androidx.compose.animation.core.animateDpAsState(if (checked) 21.dp else 2.dp)
    val innerAccessibility = if (accessible) Modifier else Modifier.clearAndSetSemantics {}
    Box(
        modifier = modifier.size(width = 52.dp, height = 32.dp).clip(RoundedCornerShape(16.dp))
            .background(trackColor).clickable(enabled = enabled, indication = null, interactionSource = remember { MutableInteractionSource() }) {
                onCheckedChange(!checked)
            }.then(innerAccessibility),
    ) {
        Box(
            modifier = Modifier.offset(x = thumbOffset, y = 2.dp).size(28.dp).shadow(3.dp, CircleShape)
                .clip(CircleShape).background(Color.White),
        )
    }
}

@Composable
fun CouiSwitchRow(
    title: String,
    subtitle: String = "",
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    GallerySwitchRow(
        title = title,
        checked = checked,
        onCheckedChange = onCheckedChange,
        subtitle = subtitle.ifBlank { null },
        enabled = enabled,
        modifier = modifier,
    )
}

/**
 * Genuine COUIChip selector. With [expand] = true each chip fills an equal column of a row.
 */
@Composable
fun CouiChipTabs(
    options: List<String>,
    selectedIndex: Int,
    onSelectedChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    expand: Boolean = false,
) {
    val bridge = LocalCouiBridge.current
    val colors = LocalCouiColors.current
    val blurRegistry = LocalMainPageNativeBlurRegistry.current
    val onSelState = rememberUpdatedState(onSelectedChange)
    val selectedState = rememberUpdatedState(selectedIndex)

    if (bridge != null) {
        val dark = colors.isDark
        key(dark, options.joinToString("|"), expand) {
            Row(
                modifier = modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                options.forEachIndexed { idx, label ->
                    AndroidView(
                        modifier = if (expand) Modifier.weight(1f) else Modifier,
                        factory = {
                            bridge.createChip(dark, options[idx], idx == selectedIndex) {
                                onSelState.value(idx)
                            }.apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    if (expand) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                )
                                minimumHeight = bridge.dp(48f)
                                (this as? TextView)?.maxLines = 1
                                accessibilityDelegate = object : View.AccessibilityDelegate() {
                                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                                        super.onInitializeAccessibilityNodeInfo(host, info)
                                        val isSelected = idx == selectedState.value
                                        info.isCheckable = true
                                        info.isChecked = isSelected
                                        info.isSelected = isSelected
                                    }
                                }
                                blurRegistry?.register(this)
                            }
                        },
                        update = { v ->
                            blurRegistry?.register(v)
                            v.minimumHeight = bridge.dp(48f)
                            bridge.setChipChecked(v, idx == selectedIndex)
                        },
                        onRelease = { v -> blurRegistry?.unregister(v) },
                    )
                }
            }
        }
        return
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEachIndexed { idx, label ->
            Box(
                modifier = (if (expand) Modifier.weight(1f) else Modifier)
                    .heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp))
                    .background(if (idx == selectedIndex) colors.primary else colors.chipGroupBg)
                    .clickable(role = Role.Tab, indication = null, interactionSource = remember { MutableInteractionSource() }) { onSelectedChange(idx) }
                    .semantics {
                        role = Role.Tab
                        selected = (idx == selectedIndex)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    style = CouiFonts.scaledStyle(
                        if (idx == selectedIndex) TypeScale.chipSelected else TypeScale.chipUnselected,
                        if (idx == selectedIndex) CouiType.chipSelected else CouiType.chipUnselected,
                    ),
                    color = if (idx == selectedIndex) Color.White else colors.labelPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
        }
    }
}

@Composable
fun CouiLinearProgress(progress: Float, modifier: Modifier = Modifier, color: Color? = null) {
    val bridge = LocalCouiBridge.current
    val colors = LocalCouiColors.current
    val blurRegistry = LocalMainPageNativeBlurRegistry.current
    val accent = color ?: colors.primary
    if (bridge != null) {
        val dark = colors.isDark
        key(dark) {
            AndroidView(
                modifier = modifier.fillMaxWidth().height(4.dp),
                factory = {
                    bridge.createProgressBar(dark, max = 1000, progress = (progress.coerceIn(0f, 1f) * 1000).toInt(), color = accent.toArgbInt())
                        .apply {
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                            blurRegistry?.register(this)
                        }
                },
                update = { pb: ProgressBar ->
                    blurRegistry?.register(pb)
                    bridge.updateProgressBar(pb, 1000, (progress.coerceIn(0f, 1f) * 1000).toInt(), accent.toArgbInt())
                },
                onRelease = { pb -> blurRegistry?.unregister(pb) },
            )
        }
        return
    }
    Box(modifier = modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(colors.chipGroupBg)) {
        Box(modifier = Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).height(4.dp).background(accent))
    }
}

@Composable
fun CouiProgressRing(
    progress: Float,
    modifier: Modifier = Modifier,
    strokeWidth: Dp = 4.dp,
    size: Dp = 44.dp,
    centerText: String? = null,
) {
    val bridge = LocalCouiBridge.current
    val colors = LocalCouiColors.current
    if (bridge != null) {
        val dark = colors.isDark
        key(dark) {
            Box(modifier = modifier.size(size), contentAlignment = Alignment.Center) {
                AndroidView(
                    modifier = Modifier.size(size),
                    factory = {
                        bridge.createCircularProgress(dark, size.value.toInt(), (progress.coerceIn(0f, 1f) * 100).toInt(), colors.primary.toArgbInt())
                            .apply { layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }
                    },
                    update = { v ->
                        bridge.updateCircularProgress(v, (progress.coerceIn(0f, 1f) * 100).toInt())
                    },
                )
                if (centerText != null) {
                    Text(centerText, style = CouiType.ringPercent, color = colors.labelPrimary)
                }
            }
        }
        return
    }
    Box(modifier = modifier.size(size), contentAlignment = Alignment.Center) {
        Text(centerText ?: "${(progress * 100).toInt()}", style = CouiType.ringPercent, color = colors.labelPrimary)
    }
}

/**
 * Gallery-style floating bottom bar host: COUIBottomFloatingAccessoryNavigationBar
 * (center capsule + left/right circular accessories) with material blur and theme-colored spotlight.
 * Container has NO background — scrolling content behind the bar shows through the gaps and glass.
 */
@Composable
fun CouiBottomFloatingNav(
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onImport: () -> Unit = {},
    onImportLongPress: () -> Unit = {},
    onSettings: () -> Unit = {},
    settingsActive: Boolean = false,
    importExpanded: Boolean = false,
    onFallbackSource: (Int, View) -> Unit = { _, _ -> },
    onFallbackCenterBounds: ((android.graphics.Rect) -> Unit)? = null,
    onHostReady: (com.imaging.capability.ui.coui.CouiBridge.GalleryBottomBarHost?) -> Unit = {},
) {
    val bridge = LocalCouiBridge.current
    val colors = LocalCouiColors.current
    val onSelState = rememberUpdatedState(onSelect)
    val onImportState = rememberUpdatedState(onImport)
    val onImportLongPressState = rememberUpdatedState(onImportLongPress)
    val onSettingsState = rememberUpdatedState(onSettings)

    if (bridge != null) {
        val dark = colors.isDark
        val hostHolder = remember { arrayOfNulls<com.imaging.capability.ui.coui.CouiBridge.GalleryBottomBarHost>(1) }
        val onHostReadyState = rememberUpdatedState(onHostReady)
        // Clear host ONLY when CouiBottomFloatingNav itself leaves composition — NOT on dark/light
        // theme swaps where key(dark) mounts the replacement host before old effects dispose.
        DisposableEffect(Unit) {
            onDispose {
                hostHolder[0] = null
                onHostReadyState.value(null)
            }
        }
        key(dark) {
            Box(
                modifier = modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 4.dp),
                contentAlignment = Alignment.BottomCenter,
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxWidth().wrapContentHeight(align = Alignment.Bottom),
                    factory = {
                        bridge.createGalleryBottomBar(
                            dark = dark,
                            selectedIndex = selectedIndex,
                            onTabSelected = { id -> onSelState.value(id) },
                            onImportClick = { onImportState.value() },
                            onSettingsClick = { onSettingsState.value() },
                            onImportLongPress = { onImportLongPressState.value() },
                        ).apply {
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                            hostHolder[0] = this
                            onHostReadyState.value(this)
                        }
                    },
                    update = { host ->
                        if (hostHolder[0] !== host) {
                            hostHolder[0] = host
                            onHostReadyState.value(host)
                        }
                        host.updateSelected(selectedIndex)
                        host.setSettingsActive(settingsActive)
                        host.setImportExpanded(importExpanded)
                    },
                )
            }
        }
        return
    }

    // Fallback for non-ColorOS devices
    val tabs = listOf("转换" to 0, "结果" to 1)
    Box(
        modifier = modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 18.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            @Composable
            fun accessory(index: Int, res: Int, description: String, onClick: () -> Unit, onLongClick: (() -> Unit)? = null) {
                val current = rememberUpdatedState(onClick)
                val currentLong = rememberUpdatedState(onLongClick)
                AndroidView(modifier = Modifier.size(48.dp), factory = { ctx ->
                    android.widget.ImageButton(ctx).apply {
                        setImageResource(res)
                        contentDescription = description
                        val circle = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(colors.card.toArgbInt())
                        }
                        tag = circle
                        background = android.graphics.drawable.RippleDrawable(
                            android.content.res.ColorStateList.valueOf(0x22000000), circle, null)
                        setPadding(0, 0, 0, 0)
                        setOnClickListener { current.value() }
                        if (onLongClick != null) {
                            setOnLongClickListener {
                                performCrispHaptic(this, minIntervalMs = 80L, light = false)
                                currentLong.value?.invoke()
                                true
                            }
                        }
                        onFallbackSource(index, this)
                    }
                }, update = {
                    (it.tag as? android.graphics.drawable.GradientDrawable)?.setColor(colors.card.toArgbInt())
                    it.setColorFilter(colors.labelSecondary.toArgbInt())
                })
            }
            accessory(0, R.drawable.ic_nav_tune, "设置", onSettings)
            Row(
                modifier = Modifier
                    .onGloballyPositioned { coords ->
                        val b = coords.boundsInWindow()
                        onFallbackCenterBounds?.invoke(
                            android.graphics.Rect(b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt()),
                        )
                    }
                    .clip(RoundedCornerShape(32.dp))
                    .background(colors.card.copy(alpha = 0.96f))
                    .padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                tabs.forEach { (label, idx) ->
                    val sel = selectedIndex == idx
                    Text(
                        text = label,
                        style = if (sel) CouiType.chipSelected else CouiType.chipUnselected,
                        color = if (sel) colors.primary else colors.labelSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clip(RoundedCornerShape(24.dp))
                            .clickable(role = Role.Tab) { onSelect(idx) }
                            .semantics { selected = sel }
                            .heightIn(min = 48.dp).wrapContentSize().padding(horizontal = 14.dp, vertical = 6.dp),
                    )
                }
            }
            accessory(1, R.drawable.ic_nav_add, "添加照片", onImport, onLongClick = onImportLongPress)
        }
    }
}

@Composable
fun CouiBadge(text: String, color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.clip(RoundedCornerShape(6.dp)).background(color).padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = CouiType.tag, color = Color.White, maxLines = 1)
    }
}

@Composable
fun CouiDivider(modifier: Modifier = Modifier) {
    val colors = LocalCouiColors.current
    Box(modifier = modifier.fillMaxWidth().height(0.5.dp).background(colors.divider))
}

// ---------------------------------------------------------------------------
// ColorOS Gallery settings-page primitives
// Sampled from Gallery 17.40.4:
//  - page bg #000000, group card #1A1A1A radius ~24dp, card left/right 18dp
//  - group header aligned with row text inset (18dp inside card), 13sp Medium grey
//  - row min height ~56dp, horizontal text inset 18dp, divider inset 18dp on both sides
// ---------------------------------------------------------------------------

@Composable
fun GalleryGroupHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = LocalCouiColors.current
    Row(
        modifier = modifier.fillMaxWidth().padding(start = 18.dp, end = 4.dp, top = if (trailing == null) 24.dp else 6.dp, bottom = if (trailing == null) 10.dp else 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            title,
            modifier = Modifier.weight(1f).semantics { heading() },
            style = CouiFonts.scaledStyle(TypeScale.groupHeader, CouiType.groupHeader),
            color = colors.labelSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailing != null) trailing()
    }
}

@Composable
fun GalleryGroupCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    CouiCard(modifier = modifier, cornerRadius = 24.dp, content = content)
}

@Composable
fun GalleryDivider() {
    val colors = LocalCouiColors.current
    Box(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp).height(0.5.dp).background(colors.divider),
    )
}

@Composable
fun GalleryChevronRight(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(14.dp)) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.30f, h * 0.20f)
            lineTo(w * 0.68f, h * 0.50f)
            lineTo(w * 0.30f, h * 0.80f)
        }
        drawPath(path, color = tint, style = Stroke(width = 2.2f * density, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
fun GallerySpinnerArrows(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(14.dp)) {
        val w = size.width
        val h = size.height
        val sw = Stroke(width = 1.8f * density, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val up = Path().apply {
            moveTo(w * 0.22f, h * 0.34f)
            lineTo(w * 0.50f, h * 0.08f)
            lineTo(w * 0.78f, h * 0.34f)
        }
        val down = Path().apply {
            moveTo(w * 0.22f, h * 0.66f)
            lineTo(w * 0.50f, h * 0.92f)
            lineTo(w * 0.78f, h * 0.66f)
        }
        drawPath(up, color = tint, style = sw)
        drawPath(down, color = tint, style = sw)
    }
}

@Composable
fun GalleryRow(
    title: String,
    modifier: Modifier = Modifier,
    value: String? = null,
    showChevron: Boolean = false,
    showSpinnerArrow: Boolean = false,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    titleColor: Color? = null,
    valueColor: Color? = null,
    valueStyle: TextStyle = CouiType.bodyM,
    minHeight: Dp = 56.dp,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = LocalCouiColors.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val interactive = onClick != null && enabled
    val rowModifier = Modifier
        .fillMaxWidth()
        .then(
            if (interactive) {
                Modifier
                    .background(if (pressed) colors.pressOverlay else Color.Transparent)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        role = Role.Button,
                        onClick = onClick,
                    )
            } else Modifier,
        )
        .padding(horizontal = 18.dp, vertical = 8.dp)
        .heightIn(min = minHeight - 16.dp)

    Row(
        modifier = rowModifier.then(modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(12.dp))
        }
        Text(
            text = title,
            style = CouiType.headlineXs,
            color = titleColor ?: if (enabled) colors.labelPrimary else colors.labelTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (value != null) {
            Spacer(Modifier.width(10.dp))
            Text(
                text = value,
                style = valueStyle,
                color = valueColor ?: colors.labelSecondary.copy(alpha = if (enabled) 0.85f else 0.4f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 180.dp),
            )
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
        if (showSpinnerArrow || showChevron) {
            Spacer(Modifier.width(6.dp))
            if (showSpinnerArrow) {
                GallerySpinnerArrows(tint = colors.labelSecondary.copy(alpha = 0.75f))
            } else {
                GalleryChevronRight(tint = colors.labelSecondary.copy(alpha = 0.65f))
            }
        }
    }
}

@Composable
fun GallerySwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    endHint: String? = null,
    enabled: Boolean = true,
) {
    val colors = LocalCouiColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                title,
                style = CouiType.headlineXs,
                color = if (enabled) colors.labelPrimary else colors.labelTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    subtitle,
                    style = CouiType.bodyXs,
                    color = colors.labelSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!endHint.isNullOrBlank()) {
                Text(endHint, style = CouiType.bodyXs, color = colors.labelSecondary, maxLines = 1)
                Spacer(Modifier.width(8.dp))
            }
            CouiSwitch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                modifier = Modifier.clearAndSetSemantics {},
                enabled = enabled,
                accessible = false,
            )
        }
    }
}

@Composable
fun GalleryIconCircle(
    iconRes: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    onNativeViewReady: ((View?) -> Unit)? = null,
) {
    val bridge = LocalCouiBridge.current
    val colors = LocalCouiColors.current
    val clickState = rememberUpdatedState(onClick)
    val descState = rememberUpdatedState(contentDescription)
    val nativeReadyState = rememberUpdatedState(onNativeViewReady)
    val shadowDrawer = remember { com.imaging.capability.ui.material.SdfDropShadowDrawer() }
    val shadowModifier = modifier.drawBehind {
        drawCouiGroundedBottomShadow(
            shadowDrawer = shadowDrawer,
            left = 0f,
            top = 0f,
            right = size.width,
            bottom = size.height,
            cornerRadius = minOf(size.width, size.height) * 0.5f,
            dark = colors.isDark,
            strength = 1.0f,
            cutoutInterior = true,
        )
    }
    if (bridge != null) {
        val dark = colors.isDark
        DisposableEffect(Unit) {
            onDispose { nativeReadyState.value?.invoke(null) }
        }
        key(dark) {
            AndroidView(
                modifier = shadowModifier.size(48.dp),
                factory = {
                    bridge.createIconCircleButton(dark, iconRes, descState.value) { clickState.value() }.apply {
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        nativeReadyState.value?.invoke(this)
                    }
                },
                update = { v ->
                    v.contentDescription = descState.value
                    nativeReadyState.value?.invoke(v)
                },
            )
        }
        return
    }
    val circleFill = if (colors.isDark) Color(0xCC22252C) else Color(0xE6FAFBFD)
    val circleRim = if (colors.isDark) Color(0x36FFFFFF) else Color(0xD8FFFFFF)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = if (pressed) tweenSpec(110) else springSpec(),
        label = "iconCirclePress",
    )
    Box(
        modifier = modifier
            .size(48.dp)
            .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
            .clip(CircleShape)
            .background(circleFill)
            .border(1.dp, circleRim, CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { descState.value?.let { this.contentDescription = it } },
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.foundation.Image(
            painter = androidx.compose.ui.res.painterResource(iconRes),
            contentDescription = null,
            modifier = Modifier.size(22.dp),
            colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(colors.labelPrimary),
        )
    }
}

/**
 * Pins a single-line [Text]'s **visual glyph ink bottom** to a fixed pixel row inside a fixed-height
 * [slotHeight] slot, independent of script and font fallback metrics.
 *
 * Latin capitals ("JPEG XL") sit on the alphabetic baseline while CJK glyphs ("结果") hang slightly
 * below it, and CJK fallback font metrics produce a taller line box. Pinning `FirstBaseline` alone
 * still let the visible bottom edge jump between tabs, and letting the slot grow with the line box
 * shifted everything below it. Measuring tight glyph bounds with a matching [TextPaint] puts both
 * scripts' visible bottom edges on the exact same pixel row while keeping Latin capitals optically
 * centred in the slot (and aligned with adjacent 48 dp icon buttons). Layout bounds never change.
 */
internal fun Modifier.visualBaselineSlot(
    text: String,
    style: TextStyle,
    slotHeight: Dp,
): Modifier {
    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    val ink = android.graphics.Rect()
    val capInk = android.graphics.Rect()
    return layout { measurable, constraints ->
        val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
        val slotPx = slotHeight.roundToPx()
        paint.textSize = style.fontSize.toPx()
        val weight = style.fontWeight?.weight ?: 400
        paint.typeface = runCatching {
            CouiFonts.nativeSansTypeface(weight)
        }.getOrElse {
            Typeface.create(Typeface.SANS_SERIF, weight, false)
        }
        if (text.isNotEmpty()) {
            paint.getTextBounds(text, 0, text.length, ink)
        } else {
            ink.setEmpty()
        }
        paint.getTextBounds("H", 0, 1, capInk)
        val capH = capInk.height().coerceAtLeast(1)
        val baseline = placeable[FirstBaseline]
        val y = if (baseline == AlignmentLine.Unspecified) {
            (slotPx - placeable.height) / 2
        } else {
            val targetInkBottom = (slotPx + capH) / 2
            targetInkBottom - baseline - ink.bottom
        }
        layout(placeable.width, slotPx) { placeable.place(0, y) }
    }
}

/** Gallery large-title page header ("照片" style) with optional circular top-right icon buttons. */
@Composable
fun GalleryLargeHeader(
    title: String,
    modifier: Modifier = Modifier,
    actions: List<Int> = emptyList(),
    actionModifier: Modifier = Modifier,
    onActionClick: ((Int) -> Unit)? = null,
    onActionNativeViewReady: ((Int, View?) -> Unit)? = null,
    showBack: Boolean = false,
    onBack: (() -> Unit)? = null,
) {
    val colors = LocalCouiColors.current
    val largeTitleStyle = remember(CouiFonts.systemFontWeightSpec) {
        CouiType.displayS.copy(
            letterSpacing = (-0.3).sp,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
        )
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = if (showBack) 0.dp else 8.dp,
                end = 0.dp,
                top = 14.dp,
                bottom = 8.dp,
            )
            .height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBack) {
            GalleryIconCircle(
                iconRes = R.drawable.ic_nav_back,
                onClick = { onBack?.invoke() },
                contentDescription = "返回",
            )
            Spacer(Modifier.width(12.dp))
            Text(
                title,
                color = colors.labelPrimary,
                style = CouiType.headlineL,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Text(
                title,
                color = colors.labelPrimary,
                style = largeTitleStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .visualBaselineSlot(title, largeTitleStyle, 48.dp),
            )
        }
        if (showBack) Spacer(Modifier.weight(1f))
        actions.forEachIndexed { i, res ->
            if (i > 0) Spacer(Modifier.width(8.dp))
            GalleryIconCircle(
                iconRes = res,
                modifier = actionModifier,
                onClick = { onActionClick?.invoke(i) },
                contentDescription = if (res == R.drawable.ic_tab_about) "关于" else null,
                onNativeViewReady = onActionNativeViewReady?.let { cb -> { v -> cb(i, v) } },
            )
        }
    }
}

@Composable
fun CouiTopBar(
    title: String,
    subtitle: String? = null,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
) {
    GalleryLargeHeader(title = title)
}
