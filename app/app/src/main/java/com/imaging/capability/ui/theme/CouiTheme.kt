package com.imaging.capability.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.animation.core.CubicBezierEasing
import com.imaging.capability.ui.coui.CouiBridge

@Immutable
data class CouiColors(
    val backgroundWithCard: Color,
    val background: Color,
    val card: Color,
    val elevated: Color,
    val labelPrimary: Color,
    val labelSecondary: Color,
    val labelTertiary: Color,
    val onPrimary: Color,
    val primary: Color,
    val primaryDisabled: Color,
    val pressOverlay: Color,
    val buttonSubBg: Color,
    val buttonSubPress: Color,
    val chipGroupBg: Color,
    val chipSelectedBg: Color,
    val divider: Color,
    val error: Color,
    val success: Color,
    val onImageScrim: Color,
    val isDark: Boolean,
)

val CouiLightColors = CouiColors(
    backgroundWithCard = Color(0xFFF0F1F2),
    background = Color(0xFFFFFFFF),
    card = Color(0xFFFFFFFF),
    elevated = Color(0xFFFFFFFF),
    labelPrimary = Color(0xE6000000),
    labelSecondary = Color(0x8A000000),
    labelTertiary = Color(0x42000000),
    onPrimary = Color(0xFFFFFFFF),
    primary = Color(0xFF0080FF),
    primaryDisabled = Color(0x4D0080FF),
    pressOverlay = Color(0x14000000),
    buttonSubBg = Color(0x14000000),
    buttonSubPress = Color(0x1F000000),
    chipGroupBg = Color(0xFFE5E6E8),
    chipSelectedBg = Color(0xFFFFFFFF),
    divider = Color(0x14000000),
    error = Color(0xFFDB382C),
    success = Color(0xFF00BD13),
    onImageScrim = Color(0x73000000),
    isDark = false,
)

val CouiDarkColors = CouiColors(
    backgroundWithCard = Color(0xFF000000),
    background = Color(0xFF000000),
    card = Color(0xFF1A1A1A),
    elevated = Color(0xFF1E1E1E),
    labelPrimary = Color(0xE6FFFFFF),
    labelSecondary = Color(0x8AFFFFFF),
    labelTertiary = Color(0x66FFFFFF),
    onPrimary = Color(0xFFFFFFFF),
    primary = Color(0xFF1A8CFF),
    primaryDisabled = Color(0x4D1A8CFF),
    pressOverlay = Color(0x26FFFFFF),
    buttonSubBg = Color(0x26FFFFFF),
    buttonSubPress = Color(0x3DFFFFFF),
    chipGroupBg = Color(0x33202020),
    chipSelectedBg = Color(0xFF505050),
    divider = Color(0x1FFFFFFF),
    error = Color(0xFFFF6C61),
    success = Color(0xFF24B232),
    onImageScrim = Color(0x99000000),
    isDark = true,
)

/** Resolve official COUI theme tokens directly from the running Gallery COUI theme. */
fun couiColorsFromBridge(bridge: CouiBridge.Bridge, dark: Boolean): CouiColors {
    val base = if (dark) CouiDarkColors else CouiLightColors
    fun c(name: String, fallback: Color): Color {
        val v = bridge.themeColor(name, dark, 0)
        return if (v != 0) Color(v) else fallback
    }
    val primary = c("couiColorPrimary", base.primary)
    val labelPrimary = c("couiColorLabelPrimary", base.labelPrimary)
    return base.copy(
        backgroundWithCard = c("couiColorBackgroundWithCard", base.backgroundWithCard),
        background = c("couiColorBackground", base.background),
        // Keep solid card color for non-COUI Compose surfaces (e.g. top bar), COUICardView uses real material card color.
        card = c("couiColorCardSolid", base.card).takeIf { it.alpha == 1f } ?: base.card,
        labelPrimary = labelPrimary,
        labelSecondary = c("couiColorLabelSecondary", base.labelSecondary),
        labelTertiary = c("couiColorLabelTertiary", base.labelTertiary),
        primary = primary,
        primaryDisabled = primary.copy(alpha = 0.35f),
        divider = c("couiColorDivider", base.divider),
        error = c("couiColorError", base.error),
    )
}

val LocalCouiColors = staticCompositionLocalOf { CouiLightColors }
val LocalCouiBridge = staticCompositionLocalOf<CouiBridge.Bridge?> { null }

/**
 * Live typography tokens. Custom getters re-read [CouiFonts.baseStyle] (backed by `mutableStateOf`)
 * on every read so that reading `CouiType.xxx` inside composition subscribes to ColorOS 无极字重
 * changes while returning cached `TextStyle` instances when unchanged.
 */
object CouiType {
    val caption: TextStyle get() = CouiFonts.baseStyle(TypeScale.caption)
    val bodyXs: TextStyle get() = CouiFonts.baseStyle(TypeScale.bodyXS)
    val bodyS: TextStyle get() = CouiFonts.baseStyle(TypeScale.bodyS)
    val bodyM: TextStyle get() = CouiFonts.baseStyle(TypeScale.bodyM)
    val bodyL: TextStyle get() = CouiFonts.baseStyle(TypeScale.bodyL)
    val bodyXl: TextStyle get() = CouiFonts.baseStyle(TypeScale.bodyXL)

    val tabularXs: TextStyle get() = CouiFonts.baseStyle(TypeScale.summaryXsTabular)
    val tabularS: TextStyle get() = CouiFonts.baseStyle(TypeScale.summaryTabular)
    val tabularM: TextStyle get() = CouiFonts.baseStyle(TypeScale.summaryMtabular)
    val tabularDisplay: TextStyle get() = CouiFonts.baseStyle(TypeScale.tabularDisplay)
    val progressPercent: TextStyle get() = CouiFonts.baseStyle(TypeScale.progressPercent)
    val ringPercent: TextStyle get() = CouiFonts.baseStyle(TypeScale.ringPercent)
    val metricBodyXs: TextStyle get() = CouiFonts.baseStyle(TypeScale.metricBodyXs)
    val metricBodyS: TextStyle get() = CouiFonts.baseStyle(TypeScale.metricBodyS)
    val metricBodyM: TextStyle get() = CouiFonts.baseStyle(TypeScale.metricBodyM)
    val metricDisplay: TextStyle get() = CouiFonts.baseStyle(TypeScale.metricDisplay)

    val headlineXs: TextStyle get() = CouiFonts.baseStyle(TypeScale.headlineXS)
    val headlineS: TextStyle get() = CouiFonts.baseStyle(TypeScale.headlineS)
    val headlineM: TextStyle get() = CouiFonts.baseStyle(TypeScale.headlineM)
    val headlineL: TextStyle get() = CouiFonts.baseStyle(TypeScale.headlineL)
    val displayXs: TextStyle get() = CouiFonts.baseStyle(TypeScale.displayXS)
    val displayS: TextStyle get() = CouiFonts.baseStyle(TypeScale.displayS)

    val buttonLarge: TextStyle get() = CouiFonts.baseStyle(TypeScale.buttonL)
    val buttonMedium: TextStyle get() = CouiFonts.baseStyle(TypeScale.buttonM)
    val buttonSmall: TextStyle get() = CouiFonts.baseStyle(TypeScale.buttonS)
    val tag: TextStyle get() = CouiFonts.baseStyle(TypeScale.tag)
    val chipSelected: TextStyle get() = CouiFonts.baseStyle(TypeScale.chipSelected)
    val chipUnselected: TextStyle get() = CouiFonts.baseStyle(TypeScale.chipUnselected)
    val groupHeader: TextStyle get() = CouiFonts.baseStyle(TypeScale.groupHeader)
    val badgeLabel: TextStyle get() = CouiFonts.baseStyle(TypeScale.badgeLabel)

    val prose: TextStyle get() = CouiFonts.baseStyle(TypeScale.prose)
    val proseBalanced: TextStyle get() = CouiFonts.baseStyle(TypeScale.proseBalanced)
    val dialogBody: TextStyle get() = CouiFonts.baseStyle(TypeScale.dialogBody)
    val noteError: TextStyle get() = CouiFonts.baseStyle(TypeScale.noteError)
    val monoValue: TextStyle get() = CouiFonts.baseStyle(TypeScale.monoValue)
    val codeBody: TextStyle get() = CouiFonts.baseStyle(TypeScale.codeBody)
}

object CouiMotion {
    val EaseStandard = CubicBezierEasing(0.33f, 0.0f, 0.67f, 1.0f)
    val EaseIn = CubicBezierEasing(0.0f, 0.0f, 0.1f, 1.0f)
    val EaseMove = CubicBezierEasing(0.3f, 0.0f, 0.1f, 1.0f)
    val EaseOut = CubicBezierEasing(0.3f, 0.0f, 1.0f, 1.0f)
}

object CouiRadius {
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 20.dp
    val xxl = 24.dp
    val xxxl = 28.dp
}

@Composable
fun CouiTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val bridgeRetryState = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val bridgeRetry = bridgeRetryState.intValue
    val bridge = remember(context, bridgeRetry) { CouiBridge.obtain(context) }
    // CouiBridge.obtain serialises in-flight preloads and cools down failures for 1.5 s. On a
    // transient cold-start failure, retry a few times and then stay completely idle (no timer loops
    // on devices without COUI).
    androidx.compose.runtime.LaunchedEffect(context, bridge, bridgeRetry) {
        if (bridge == null && bridgeRetry < 3) {
            kotlinx.coroutines.delay(1650L)
            bridgeRetryState.intValue = bridgeRetry + 1
        }
    }
    androidx.compose.runtime.LaunchedEffect(bridge, darkTheme) {
        bridge?.ensureMaterialState(darkTheme)
        // Keep auto 无极字重 (status=2: night 500 / day 550) and configuration-based modes fresh.
        CouiFonts.refreshSystemFontWeight(context)
    }
    val colors = remember(bridge, darkTheme) {
        if (bridge != null) couiColorsFromBridge(bridge, darkTheme) else if (darkTheme) CouiDarkColors else CouiLightColors
    }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalCouiColors provides colors,
        LocalCouiBridge provides bridge,
        content = { androidx.compose.material3.ProvideTextStyle(CouiType.bodyXl, content) },
    )
}

fun couiShape(radiusDp: Int): RoundedCornerShape = RoundedCornerShape(radiusDp)
