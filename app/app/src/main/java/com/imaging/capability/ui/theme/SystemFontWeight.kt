package com.imaging.capability.ui.theme

import java.io.File
import java.io.RandomAccessFile

/**
 * Pure-Kotlin model of ColorOS "无极字重" (infinite / continuous font-weight) settings, mapping COUI
 * nominal weights to the exact `wght` target that ColorOS's own framework produces for our app.
 *
 * Verified against ColorOS framework sources on PMA110 (`OplusFontUtils`, `OplusBaseFontUtils`,
 * `OplusContextUtil`, `Typeface`) and device measurement:
 *  - Setting key: `Settings.System["font_variation_settings"]` (int).
 *    * Bits 12..15 (`(raw and 0xF000) ushr 12`) = status:
 *      0 = 关闭无极字重 (inactive), 1 = OPPO Sans 手动滑块, 2 = 自动 (白天 550 / 夜间 500),
 *      3 = OnePlus Sans 滑块, 5 = 衬线模式. Others = inactive.
 *    * Bits 0..11 (`raw and 0x0FFF`) = base `wght` (`mFontVariation`).
 *      ColorOS default constant is `FONT_VARIATION_SETTING_DEFAULT = 4646 (0x1226)` → status 1, base 550.
 *    * `Configuration.fontWeightAdjustment` is unused by ColorOS (always 0 on PMA110).
 *  - `OplusFontUtils.getVariationFontFromCache` formula (lines 436–456):
 *      1. `baseQ = (base / 10) * 10` (10-step quantization).
 *      2. For non-OplusStyle apps (`com.imaging.capability` is not an OPPO official package and uses non-Oplus
 *         theme), with `CHANGE_BOLD_TO_MEDIUM` (`debug.change.bold.toMedium`, default true) enabled and
 *         system typeface (`isSystemTypeface()` true for `sans-serif`):
 *         `iMax = max(0, ((w - 500) * 6) / 10 + 30)`; when `w >= 400 && baseQ >= iMax`,
 *         `baseAdj = baseQ - iMax` (`adjustBoldWghtVariation`). This also builds in >=20-unit spacing
 *         between medium weights 500/550/600.
 *      3. `target = baseAdj + (w - 550)` (`FONT_WEIGHT_CAST_WGHT` maps each multiple of 100 to itself,
 *         so `num - 550 == w - 550` for every weight).
 *      4. status 3 minimum 178; ColorOS clamp `[100, 1000]`, then physical `fvar` `wght` axis clamp
 *         (OPPO Sans 4.0 on PMA110 is `[100, 700]`).
 */
data class SystemFontWeightSpec(
    val enabled: Boolean,
    val baseWght: Int = SystemFontWeight.NEUTRAL_BASE,
    val axisMin: Float = 100f,
    val axisMax: Float = 700f,
    val isOnePlusFont: Boolean = false,
) {
    init {
        require(!enabled || (axisMax > axisMin && axisMin.isFinite() && axisMax.isFinite())) {
            "axisMax must exceed axisMin when enabled (got $axisMin..$axisMax)"
        }
    }

    /** Maps a COUI nominal weight (e.g. 400/500/550/600) to the exact `wght` axis coordinate ColorOS renders. */
    fun mapWeight(nominalWeight: Int): Float =
        if (!enabled) nominalWeight.toFloat()
        else SystemFontWeight.mapWeight(nominalWeight, baseWght, axisMin, axisMax, isOnePlusFont)

    fun mapWeight(nominalWeight: Float): Float =
        if (!enabled) nominalWeight
        else SystemFontWeight.mapWeight(nominalWeight.toInt(), baseWght, axisMin, axisMax, isOnePlusFont)

    companion object {
        val Disabled = SystemFontWeightSpec(enabled = false)
    }
}

object SystemFontWeight {
    const val SETTING_FONT_VARIATION_SETTINGS: String = "font_variation_settings"

    const val STATUS_DISABLE: Int = 0
    const val STATUS_OPLUS_ENABLE: Int = 1
    const val STATUS_OPLUS_AUTO: Int = 2
    const val STATUS_ONEPLUS_ENABLE: Int = 3
    const val STATUS_OPLUS_SERIF: Int = 5

    const val NEUTRAL_BASE: Int = 550
    const val NIGHT_AUTO_BASE: Int = 500
    const val DAY_AUTO_BASE: Int = 550
    const val VARIATION_STEP: Int = 10
    const val SETTING_MIN_BASE: Int = 100
    const val SETTING_MAX_BASE: Int = 1000

    /** Sentinel returned by `Settings.System.getInt(..., -1)` when the ColorOS key does not exist. */
    const val MISSING_SETTING: Int = -1

    fun decodeColorOsStatus(rawSetting: Int): Int = (rawSetting and 0xF000) ushr 12

    /**
     * Decodes ColorOS `font_variation_settings` into an effective base `wght` to follow, or `null`
     * when our app should use unmodified COUI nominal weights (non-ColorOS, feature turned off, or
     * serif mode which does not use our OPPO Sans sans-serif family).
     *
     * Status 1 & 3 follow the user's manual slider (`raw and 0xFFF`). Status 2 (自动) follows ColorOS's
     * own auto rule (night 500 / day 550, matching `OplusFontUtils.updateConfigurationInUIMode`).
     */
    fun decodeColorOsBaseWght(rawSetting: Int, isNightMode: Boolean): Int? {
        if (rawSetting == MISSING_SETTING || rawSetting < 0) return null
        val status = decodeColorOsStatus(rawSetting)
        val rawBase = rawSetting and 0x0FFF
        return when (status) {
            STATUS_OPLUS_ENABLE, STATUS_ONEPLUS_ENABLE ->
                rawBase.coerceIn(SETTING_MIN_BASE, SETTING_MAX_BASE)
            STATUS_OPLUS_AUTO ->
                if (isNightMode) NIGHT_AUTO_BASE else DAY_AUTO_BASE
            else -> null
        }
    }

    /** ColorOS quantizes the base variation to multiples of [VARIATION_STEP] via `(base / 10) * 10`. */
    fun quantizeBase(baseWght: Int): Int = (baseWght / VARIATION_STEP) * VARIATION_STEP

    /**
     * Exact replica of ColorOS `OplusFontUtils.getVariationFontFromCache` target `wght` for a
     * non-OplusStyle app, clamped to the active font's physical `[axisMin, axisMax]` `wght` range.
     */
    fun mapWeight(
        nominal: Int,
        baseWght: Int?,
        axisMin: Float = 100f,
        axisMax: Float = 700f,
        isOnePlusFont: Boolean = false,
    ): Float {
        if (!axisMin.isFinite() || !axisMax.isFinite() || axisMax - axisMin < 50f) {
            return nominal.toFloat()
        }
        if (baseWght == null) return nominal.toFloat()

        val baseQ = quantizeBase(baseWght)
        val iMax = maxOf(0, ((nominal - 500) * 6) / 10 + 30)
        val baseAdj = if (nominal >= 400 && baseQ >= iMax) baseQ - iMax else baseQ
        var target = baseAdj + (nominal - 550)
        if (isOnePlusFont && target < 178) target = 178
        target = target.coerceIn(100, 1000)
        return target.toFloat().coerceIn(axisMin, axisMax)
    }
}

data class WghtAxisRange(
    val min: Float,
    val default: Float,
    val max: Float,
)

/**
 * Minimal read-only SFNT/OpenType `fvar` parser used to read the active system font's real `wght`
 * axis bounds (OPPO Sans 4.0 is `[100, 700]` on PMA110, not the 1000 framework constant).
 *
 * Uses pure `java.io.RandomAccessFile` so it can run and be unit-tested on JVM. Returns `null` when the
 * file is missing, unreadable, not a TrueType/OpenType font, or has no `fvar`/`wght` axis (static theme
 * font) — callers must then fall back to normal `Typeface` weight creation instead of forcing a static
 * font into a single flattened weight.
 */
object SfntFvar {
    fun readWghtAxis(file: File): WghtAxisRange? {
        if (!file.isFile || !file.canRead()) return null
        return try {
            RandomAccessFile(file, "r").use { raf -> readWghtAxis(raf) }
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    internal fun readWghtAxis(raf: RandomAccessFile): WghtAxisRange? {
        val length = raf.length()
        if (length < 12L) return null
        raf.seek(0L)
        val tag0 = raf.readInt()
        val sfntStart: Long = if (tag0 == 0x74746366) { // 'ttcf' TrueType Collection
            // TTC header: tag(4), major(2), minor(2), numFonts(4), offsetTable[0](4) at byte 12.
            if (length < 16L) return null
            raf.seek(12L)
            val firstOffset = raf.readInt().toLong() and 0xFFFFFFFFL
            if (firstOffset + 12L > length) return null
            firstOffset
        } else {
            0L
        }

        raf.seek(sfntStart)
        val sfntVersion = raf.readInt()
        // 0x00010000 TrueType, 'true' (Apple), 'OTTO' CFF OpenType, 0x74797570? Only accept known SFNT versions.
        val isSfnt = sfntVersion == 0x00010000 ||
            sfntVersion == 0x74727565 || // 'true'
            sfntVersion == 0x4F54544F    // 'OTTO'
        if (!isSfnt) return null

        val numTables = raf.readUnsignedShort()
        if (numTables <= 0 || numTables > 512) return null

        var fvarOffset = -1L
        var fvarLength = -1L
        for (i in 0 until numTables) {
            raf.seek(sfntStart + 12L + i * 16L)
            val tag = raf.readInt()
            raf.readInt() // checksum
            val offset = raf.readInt().toLong() and 0xFFFFFFFFL
            val tLength = raf.readInt().toLong() and 0xFFFFFFFFL
            if (tag == 0x66766172) { // 'fvar'
                fvarOffset = offset
                fvarLength = tLength
                break
            }
        }
        if (fvarOffset < 0L || fvarLength < 16L || fvarOffset + fvarLength > length) return null

        raf.seek(fvarOffset)
        raf.readUnsignedShort() // majorVersion
        raf.readUnsignedShort() // minorVersion
        val axesArrayOffset = raf.readUnsignedShort()
        raf.readUnsignedShort() // reserved
        val axisCount = raf.readUnsignedShort()
        val axisSize = raf.readUnsignedShort()
        if (axisCount !in 1..64 || axisSize < 20) return null

        val axesStart = fvarOffset + axesArrayOffset.toLong()
        if (axesStart + axisCount.toLong() * axisSize > fvarOffset + fvarLength) return null

        for (i in 0 until axisCount) {
            val axisPos = axesStart + i * axisSize.toLong()
            raf.seek(axisPos)
            val axisTag = raf.readInt()
            val minVal = raf.readInt() / 65536.0f
            val defVal = raf.readInt() / 65536.0f
            val maxVal = raf.readInt() / 65536.0f
            if (axisTag == 0x77676874) { // 'wght'
                if (!minVal.isFinite() || !defVal.isFinite() || !maxVal.isFinite()) return null
                if (maxVal <= minVal) return null
                return WghtAxisRange(min = minVal, default = defVal, max = maxVal)
            }
        }
        return null
    }
}
