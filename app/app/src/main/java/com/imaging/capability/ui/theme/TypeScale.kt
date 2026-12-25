package com.imaging.capability.ui.theme

import java.util.Locale

/**
 * Pure typography scale for 集团影像能力.
 *
 * Sources:
 *  - ColorOS 17 / COUI 17 official text styles (`textstyles.md`, `TextStyles.kt`): exact font sizes,
 *    weights (including `headlineS` = 18sp @ wght 550), `lineSpacingMultiplier` and the ColorOS font
 *    metrics height factor `1.1719`.
 *  - Typography rules from https://cuvii.dev/notes/typography/:
 *      * hierarchy levers in moderation (size, weight, color — usually pick two, not all);
 *      * line height tuned to role (compact single-line summary vs comfortable multi-line prose);
 *      * `tabular-nums` for digits that align or update, monospace for code / versions / parameter logs;
 *      * proximity and paragraph structure over raw text walls; avoid orphan units split from numbers.
 *
 * This file intentionally has no Android / Compose imports so JVM unit tests can verify every rule.
 */
const val COUI_FONT_METRICS_HEIGHT: Float = 1.1719f
const val TABULAR_NUMS_FEATURE: String = "tnum"
const val NON_BREAKING_SPACE: String = "\u00A0"

/**
 * Font-scale policy matching ColorOS COUIFontScale philosophy:
 *  - [Natural]: respect the user's system font scale without silently shrinking accessibility text.
 *  - [Button] (COUI G2): keep labels inside fixed-height capsules crisp (1.0–1.14 snap to 1.0, cap at 1.15).
 *  - [CompactHeader]: allow enlarging up to 1.35× (COUI G4-style) so headers never collide with trailing actions.
 */
data class FontScaleRule(
    val snapToBaseBelow: Float? = null,
    val maxScale: Float? = null,
) {
    companion object {
        val Natural = FontScaleRule()
        val Button = FontScaleRule(snapToBaseBelow = 1.15f, maxScale = 1.15f)
        val CompactHeader = FontScaleRule(maxScale = 1.35f)
    }
}

fun resolveFontScale(systemScale: Float, rule: FontScaleRule): Float {
    if (!systemScale.isFinite() || systemScale <= 0f) return 1f
    val threshold = rule.snapToBaseBelow
    val snapped = if (threshold != null && systemScale >= 1f && systemScale < threshold) 1f else systemScale
    return rule.maxScale?.let { snapped.coerceAtMost(it) } ?: snapped
}

/** Ratio applied to a token's sp fontSize and lineHeight to honour [FontScaleRule]. */
fun fontScaleRatio(systemScale: Float, rule: FontScaleRule): Float {
    val base = if (systemScale.isFinite() && systemScale > 0f) systemScale else 1f
    return resolveFontScale(base, rule) / base
}

data class TypeToken(
    val name: String,
    val sizeSp: Float,
    val weight: Int,
    val lineHeightSp: Float,
    val trackingEm: Float = 0f,
    val tabular: Boolean = false,
    val monospace: Boolean = false,
    val paragraphBreak: Boolean = false,
    val balancedBreak: Boolean = false,
    val scaleRule: FontScaleRule = FontScaleRule.Natural,
) {
    init {
        require(sizeSp > 0f) { "sizeSp must be positive for $name" }
        require(lineHeightSp >= sizeSp) { "lineHeightSp must be >= sizeSp for $name" }
        require(weight in 100..1000) { "weight out of range for $name" }
    }

    companion object {
        /** Builds a token from COUI's `lineSpacingMultiplier` and ColorOS font metrics height. */
        fun coui(
            name: String,
            sizeSp: Float,
            weight: Int,
            lineSpacingMultiplier: Float,
            trackingEm: Float = 0f,
            tabular: Boolean = false,
            scaleRule: FontScaleRule = FontScaleRule.Natural,
        ): TypeToken {
            val lh = round2(sizeSp * lineSpacingMultiplier * COUI_FONT_METRICS_HEIGHT)
            return TypeToken(
                name = name,
                sizeSp = sizeSp,
                weight = weight,
                lineHeightSp = lh,
                trackingEm = trackingEm,
                tabular = tabular,
                scaleRule = scaleRule,
            )
        }
    }
}

private fun round2(value: Float): Float =
    String.format(Locale.US, "%.2f", value).toFloat()

object TypeScale {
    // ---- Official COUI 17 type scale (exact TextStyles.kt parameters) ----
    // Multi-line display/headline tokens use balanced line breaking (CSS `text-wrap: balance` / Compose
    // `LineBreak.Heading`) so wrapped titles keep even line lengths; sizes, weights, line boxes and names
    // remain byte-for-byte COUI 17 values. Compact single-line row labels (`headlineXS`) stay Simple.
    val displayL = TypeToken.coui("displayL", 72f, 500, 1.1384f).copy(balancedBreak = true)
    val display = TypeToken.coui("display", 48f, 500, 1f).copy(balancedBreak = true)
    val displayM = TypeToken.coui("displayM", 36f, 600, 1.191f).copy(balancedBreak = true)
    val displayS = TypeToken.coui("displayS", 32f, 600, 1.2322f, trackingEm = -0.0094f).copy(balancedBreak = true)
    val displayXS = TypeToken.coui("displayXS", 24f, 600, 1.2f, trackingEm = -0.008f).copy(balancedBreak = true)

    val headlineL = TypeToken.coui("headlineL", 28f, 500, 1.2245f).copy(balancedBreak = true)
    val headlineM = TypeToken.coui("headlineM", 20f, 500, 1.1831f).copy(balancedBreak = true)
    val headlineS = TypeToken.coui("headlineS", 18f, 550, 1.1429f).copy(balancedBreak = true)
    val headlineXS = TypeToken.coui("headlineXS", 16f, 500, 1.158f)

    val bodyXL = TypeToken.coui("bodyXL", 16f, 400, 1.158f)
    val bodyL = TypeToken.coui("bodyL", 15f, 400, 1.1321f)
    val bodyM = TypeToken.coui("bodyM", 14f, 400, 1.2245f)
    val bodyS = TypeToken.coui("bodyS", 13f, 400, 1.1739f)
    val bodyXS = TypeToken.coui("bodyXS", 12f, 400, 1.143f)

    val buttonL = TypeToken.coui("buttonL", 16f, 500, 1.1579f, scaleRule = FontScaleRule.Button)
    val buttonM = TypeToken.coui("buttonM", 14f, 500, 1.2245f, scaleRule = FontScaleRule.Button)
    val buttonS = TypeToken.coui("buttonS", 12f, 500, 1.143f, scaleRule = FontScaleRule.Button)

    val description = TypeToken.coui("description", 12f, 500, 1.143f)
    val caption = TypeToken.coui("caption", 10f, 400, 1.2f)
    val tag = TypeToken.coui("tag", 10f, 500, 1.2f, scaleRule = FontScaleRule.Button)

    // ---- Semantic product tokens (role-named so call sites stop using ad-hoc fontSize) ----
    /** Gallery settings group title: sampled 13sp grey, Medium 500, 1.35x fontScale ceiling. */
    val groupHeader = TypeToken.coui("groupHeader", 13f, 500, 1.1739f, scaleRule = FontScaleRule.CompactHeader)

    /** Selected/unselected chip labels use size+color hierarchy with one weight step (COUI TabRow bodyM). */
    val chipSelected = TypeToken.coui("chipSelected", 14f, 500, 1.2245f, scaleRule = FontScaleRule.Button)
    val chipUnselected = TypeToken.coui("chipUnselected", 14f, 400, 1.2245f, scaleRule = FontScaleRule.Button)

    /** Compact format badge label (12sp Medium instead of heavy 14sp SemiBold shouting over the title). */
    val badgeLabel = TypeToken.coui("badgeLabel", 12f, 500, 1.143f, scaleRule = FontScaleRule.Button)

    /** Preference summary / trailing value (COUI BasicComponent summary = bodyS 13sp Normal). */
    val summary = bodyS

    /** Aligned / updating numeric summary (percentages, sizes, counts). */
    val summaryTabular = bodyS.copy(name = "summaryTabular", tabular = true)
    val summaryMtabular = bodyM.copy(name = "summaryMtabular", tabular = true)
    val summaryXsTabular = bodyXS.copy(name = "summaryXsTabular", tabular = true)

    /** Multi-line Chinese prose: 13sp with 20sp line box (comfortable reading leading) + Paragraph line break. */
    val prose = TypeToken(
        name = "prose",
        sizeSp = 13f,
        weight = 400,
        lineHeightSp = 20f,
        paragraphBreak = true,
    )

    /**
     * Short multi-line captions (2–4 lines): balanced phrase-aware breaking (LineBreak.Heading =
     * Strategy.Balanced + Strictness.Loose + WordBreak.Phrase) so no 1-word orphan line is left behind.
     */
    val proseBalanced = TypeToken(
        name = "proseBalanced",
        sizeSp = 13f,
        weight = 400,
        lineHeightSp = 20f,
        balancedBreak = true,
    )

    /** Multi-line dialog body: 14sp with 21sp line box (1.5 body leading per cuvii) + Paragraph line break. */
    val dialogBody = TypeToken(
        name = "dialogBody",
        sizeSp = 14f,
        weight = 400,
        lineHeightSp = 21f,
        paragraphBreak = true,
    )

    /** Compact 2-line error / status note: 12sp with 18sp line box so descenders never crowd. */
    val noteError = TypeToken(
        name = "noteError",
        sizeSp = 12f,
        weight = 400,
        lineHeightSp = 18f,
        paragraphBreak = true,
    )

    /** Version identifiers (`1.1.0`, `1.7.1`): monospace on the same line box as bodyM values. */
    val monoValue = TypeToken(
        name = "monoValue",
        sizeSp = 13f,
        weight = 400,
        lineHeightSp = 20.09f,
        monospace = true,
    )

    /** Technical parameter / conversion log report. */
    val codeBody = TypeToken(
        name = "codeBody",
        sizeSp = 12f,
        weight = 400,
        lineHeightSp = 18f,
        monospace = true,
    )

    /** Large tabular summary numeral (22sp Medium, slightly tighter tracking, tnum). */
    val tabularDisplay = TypeToken(
        name = "tabularDisplay",
        sizeSp = 22f,
        weight = 500,
        lineHeightSp = 28.09f,
        trackingEm = -0.008f,
        tabular = true,
    )

    /** Task row live percentage (`42%`): Medium 12sp with tabular digits to prevent horizontal jitter. */
    val progressPercent = bodyXS.copy(name = "progressPercent", weight = 500, tabular = true)

    /** Circular progress ring centre digit label. */
    val ringPercent = tag.copy(name = "ringPercent", tabular = true)

    // ---- Inline / horizontal numeric readout tokens (proportional figures, tighter tracking) ----
    // `tnum` is for column alignment and jitter-free live counters. Inside horizontal sentences such as
    // `52.35 MB → 22.89 MB` or `减小 56.3%`, `tnum` also stretches the decimal point `.` to full digit width
    // and gives narrow digits (`1`, `2`) wide side bearings, making numbers look sparse. Per cuvii's notes
    // (Linear preset `-0.011em` tracking, proportional text numerals inline), these tokens disable `tnum`
    // and tighten tracking slightly while keeping exact COUI size / weight / line box.

    /** Inline numeric summary in 12sp captions (speed + phase strings, compact metadata). */
    val metricBodyXs = bodyXS.copy(name = "metricBodyXs", tabular = false, trackingEm = -0.011f)

    /** Inline numeric summary in 13sp summaries (size transitions + delta labels on file cards). */
    val metricBodyS = bodyS.copy(name = "metricBodyS", tabular = false, trackingEm = -0.011f)

    /** Inline numeric summary in 14sp body text (`共 3 项 · 减小 56.3%`, delta headline lines). */
    val metricBodyM = bodyM.copy(name = "metricBodyM", tabular = false, trackingEm = -0.011f)

    /** Hero size readout `52.35 MB → 22.89 MB` (22sp Medium, proportional digits, compact tracking). */
    val metricDisplay = tabularDisplay.copy(name = "metricDisplay", tabular = false, trackingEm = -0.016f)

    val officialTokens: List<TypeToken> = listOf(
        displayL, display, displayM, displayS, displayXS,
        headlineL, headlineM, headlineS, headlineXS,
        bodyXL, bodyL, bodyM, bodyS, bodyXS,
        buttonL, buttonM, buttonS, description, caption, tag,
    )

    val allTokens: List<TypeToken> = officialTokens + listOf(
        groupHeader, chipSelected, chipUnselected, badgeLabel,
        summaryTabular, summaryMtabular, summaryXsTabular,
        prose, proseBalanced, dialogBody, noteError, monoValue, codeBody,
        tabularDisplay, progressPercent, ringPercent,
        metricBodyXs, metricBodyS, metricBodyM, metricDisplay,
    )

    /**
     * Weights instantiated in the variable `FontFamily`. Includes COUI's 550 for `headlineS` so
     * FontListFontFamily resolution always finds an exact (distance 0) weight match and never
     * substitutes a neighbouring instance baked with a different `wght` axis.
     */
    val variableWeights: List<Int> = listOf(300, 400, 500, 550, 600, 700)

    private val numberUnitSpace = Regex(
        """(?<=\d) +(?=(?:GB/s|MB/s|KB/s|B/s|[KMGT]B|B)(?![A-Za-z0-9]))""",
    )

    /**
     * Inserts a non-breaking space between a number and its Latin unit (`25.4 MB` → `25.4\u00A0MB`)
     * so line wrapping never strands `MB` alone on the next line. Chinese labels such as `已选 3 项`
     * are intentionally left untouched.
     */
    fun keepUnitNonBreaking(text: String): String {
        if (!text.contains(' ')) return text
        return numberUnitSpace.replace(text, NON_BREAKING_SPACE)
    }

    // Han ideographs only (Ext-A, Unified, Compatibility Ideographs). CJK punctuation such as
    // 「」（）· — — lives in U+3000–U+303F / U+FF00–U+FFEF and is intentionally excluded so we never
    // insert spaces inside brackets/quotes (e.g. never turn `「JXL」` into `「 JXL 」`).
    private val hanThenAscii = Regex("""(?<=[\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF])(?=[A-Za-z0-9])""")
    private val asciiThenHan = Regex("""(?<=[A-Za-z0-9])(?=[\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF])""")
    private val hasHanRegex = Regex("""[\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF]""")

    /**
     * Mixed CJK/Latin inline copy cleanup for **app-authored UI strings and numeric readouts**:
     *  1. [keepUnitNonBreaking] (`25.4 MB` → `25.4\u00A0MB`, never splits a unit onto the next line);
     *  2. inserts a single regular space at adjacent Han ↔ Latin-letter/digit boundaries that lack
     *     whitespace (`"共3项"` → `"共 3 项"`, `"导出PNG"` → `"导出 PNG"`), following CLREQ's ≤0.25em
     *     inter-script gap rule (regular half-width space, the same approach Apple uses).
     *
     * Idempotent, leaves existing spaces / NBSPs and CJK punctuation (`「JXL」`, `「保留原始 JPEG」`) alone.
     * Do NOT pass user filenames or free-form user input here — names should be rendered verbatim.
     */
    fun formatMixedText(text: String): String {
        val unitSafe = keepUnitNonBreaking(text)
        if (!hasHanRegex.containsMatchIn(unitSafe)) return unitSafe
        val spacedHanToAscii = hanThenAscii.replace(unitSafe, " ")
        return asciiThenHan.replace(spacedHanToAscii, " ")
    }
}
