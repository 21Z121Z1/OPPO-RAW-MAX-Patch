package com.imaging.capability.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.dp
import com.imaging.capability.ui.theme.LocalCouiColors

internal enum class EmptyStateKind {
    RAW_INPUTS,
    RESULTS,
}

/**
 * ColorOS 17 Living Flow ("凝光") empty-state illustrations for the Convert and Results tabs.
 *
 * Both variants share the exact same `112dp × 104dp` viewport, primary frosted card silhouette
 * (`22..88 × 26..84`, center `(55, 55)`), and corner seal center (`(86, 78)`), guaranteeing a
 * 0 px optical baseline shift when switching between the two tabs.
 */
@Composable
internal fun EmptyStateIllustration(
    kind: EmptyStateKind,
    modifier: Modifier = Modifier,
) {
    val colors = LocalCouiColors.current
    val dark = colors.isDark
    val pageBg = colors.backgroundWithCard
    val primary = colors.primary

    val clipShapePath = remember { Path() }
    val backPeakPath = remember { Path() }
    val frontPeakPath = remember { Path() }
    val ridgeStrokePath = remember { Path() }
    val sparkPath = remember { Path() }
    val checkPath = remember { Path() }

    Canvas(modifier = modifier.size(width = 112.dp, height = 104.dp)) {
        val s = size.width / 112f

        // Shared locked primary card frame (exact baseline match across both tabs).
        val cardL = 22f * s
        val cardT = 26f * s
        val cardW = 66f * s
        val cardH = 58f * s
        val cardR = 15f * s
        val badgeCx = 86f * s
        val badgeCy = 78f * s
        val badgeR = 13.5f * s

        // ColorOS 17 neutral frosted tonal palette (restrained, calm in both Dark & Light).
        val backCardTop = if (dark) Color(0xFF1A1D24) else Color(0xFFE6E9F0)
        val backCardBot = if (dark) Color(0xFF121419) else Color(0xFFDCDFE8)
        val backCardBorder = if (dark) Color(0x1EFFFFFF) else Color(0x14000000)

        val frontCardTop = if (dark) Color(0xFF282C35) else Color(0xFFFFFFFF)
        val frontCardBot = if (dark) Color(0xFF1A1D24) else Color(0xFFF3F5FA)
        val rimTop = if (dark) Color(0x40FFFFFF) else Color(0xF5FFFFFF)
        val rimMid = if (dark) Color(0x16FFFFFF) else Color(0x28000000)
        val rimBot = if (dark) Color(0x0AFFFFFF) else Color(0x14000000)

        val innerMatteBg = if (dark) Color(0xFF14171D) else Color(0xFFEAEEF5)
        val innerMatteBorder = if (dark) Color(0x14FFFFFF) else Color(0x10000000)
        val ambientGlow = if (dark) Color(0x0DFFFFFF) else Color(0x0A000000)

        // Subtle contact/ambient grounding ellipse under the shared baseline (y = 87).
        drawOval(
            brush = Brush.radialGradient(
                colors = listOf(ambientGlow, Color.Transparent),
                center = Offset(55f * s, 87f * s),
                radius = 36f * s,
            ),
            topLeft = Offset(19f * s, 80f * s),
            size = Size(72f * s, 14f * s),
        )

        when (kind) {
            EmptyStateKind.RAW_INPUTS -> {
                // 1. Softly tilted back RAW negative card peeking behind the primary frame.
                rotate(degrees = -9f, pivot = Offset(51f * s, 53f * s)) {
                    drawRoundRect(
                        brush = Brush.verticalGradient(
                            colors = listOf(backCardTop, backCardBot),
                            startY = 17f * s,
                            endY = 74f * s,
                        ),
                        topLeft = Offset(17f * s, 17f * s),
                        size = Size(64f * s, 57f * s),
                        cornerRadius = CornerRadius(14f * s, 14f * s),
                    )
                    drawRoundRect(
                        color = backCardBorder,
                        topLeft = Offset(17f * s, 17f * s),
                        size = Size(64f * s, 57f * s),
                        cornerRadius = CornerRadius(14f * s, 14f * s),
                        style = Stroke(width = 1.0f * s),
                    )
                }

                // 2. Primary frosted RAW photo frame (exact locked silhouette).
                drawPrimaryGlassCard(
                    left = cardL, top = cardT, width = cardW, height = cardH, radius = cardR,
                    fillTop = frontCardTop, fillBot = frontCardBot,
                    rimTop = rimTop, rimMid = rimMid, rimBot = rimBot,
                    strokePx = 1.25f * s,
                )

                // 3. Inner photo window with precision mountain silhouette + optical HDR spark.
                val matL = 29f * s
                val matT = 33f * s
                val matW = 52f * s
                val matH = 44f * s
                val matR = 9.5f * s
                clipShapePath.rewind()
                clipShapePath.addRoundRect(
                    RoundRect(Rect(matL, matT, matL + matW, matT + matH), CornerRadius(matR, matR)),
                )
                drawPath(path = clipShapePath, color = innerMatteBg)

                clipPath(clipShapePath) {
                    // Subtle sky luminescence gradient inside the RAW viewfinder window.
                    drawRect(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                if (dark) Color(0x14FFFFFF) else Color(0x66FFFFFF),
                                Color.Transparent,
                            ),
                            startY = matT,
                            endY = matT + matH * 0.65f,
                        ),
                        topLeft = Offset(matL, matT),
                        size = Size(matW, matH),
                    )

                    // Distant mountain silhouette (right peak).
                    backPeakPath.rewind()
                    backPeakPath.moveTo(46f * s, 78f * s)
                    backPeakPath.lineTo(63.5f * s, 53.5f * s)
                    backPeakPath.quadraticTo(66f * s, 50f * s, 68.5f * s, 53.5f * s)
                    backPeakPath.lineTo(84f * s, 78f * s)
                    backPeakPath.close()
                    drawPath(
                        path = backPeakPath,
                        color = if (dark) Color(0x20FFFFFF) else Color(0x1A1E293B),
                    )

                    // Foreground mountain silhouette (left peak).
                    frontPeakPath.rewind()
                    frontPeakPath.moveTo(27f * s, 78f * s)
                    frontPeakPath.lineTo(44f * s, 56f * s)
                    frontPeakPath.quadraticTo(46.8f * s, 52.5f * s, 49.6f * s, 56f * s)
                    frontPeakPath.lineTo(67f * s, 78f * s)
                    frontPeakPath.close()
                    drawPath(
                        path = frontPeakPath,
                        color = if (dark) Color(0x32FFFFFF) else Color(0x281E293B),
                    )

                    // Crisp delicate ridge highlight tracing both silhouettes.
                    ridgeStrokePath.rewind()
                    ridgeStrokePath.moveTo(28f * s, 76.5f * s)
                    ridgeStrokePath.lineTo(44.2f * s, 56.2f * s)
                    ridgeStrokePath.quadraticTo(46.8f * s, 53f * s, 49.4f * s, 56.2f * s)
                    ridgeStrokePath.lineTo(59.2f * s, 68.4f * s)
                    ridgeStrokePath.moveTo(56.5f * s, 63.2f * s)
                    ridgeStrokePath.lineTo(63.6f * s, 53.6f * s)
                    ridgeStrokePath.quadraticTo(66f * s, 50.4f * s, 68.4f * s, 53.6f * s)
                    ridgeStrokePath.lineTo(82f * s, 73f * s)
                    drawPath(
                        path = ridgeStrokePath,
                        color = if (dark) Color(0x66FFFFFF) else Color(0x4A1E293B),
                        style = Stroke(width = 1.6f * s, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )

                    // Optical 4-point HDR light glint in the upper-left sky (echoes Convert tab icon).
                    val gx = 40.5f * s
                    val gy = 43.5f * s
                    val gr = 4.6f * s
                    val gCtrl = 0.75f * s
                    sparkPath.rewind()
                    sparkPath.moveTo(gx, gy - gr)
                    sparkPath.quadraticTo(gx + gCtrl, gy - gCtrl, gx + gr, gy)
                    sparkPath.quadraticTo(gx + gCtrl, gy + gCtrl, gx, gy + gr)
                    sparkPath.quadraticTo(gx - gCtrl, gy + gCtrl, gx - gr, gy)
                    sparkPath.quadraticTo(gx - gCtrl, gy - gCtrl, gx, gy - gr)
                    sparkPath.close()
                    drawPath(
                        path = sparkPath,
                        color = if (dark) Color(0xB8FFFFFF) else Color(0x8A1E293B),
                    )
                }
                drawPath(
                    path = clipShapePath,
                    color = innerMatteBorder,
                    style = Stroke(width = 0.9f * s),
                )

                // 4. Cutout halo + restrained ColorOS primary-blue "+" action orb.
                drawCircle(color = pageBg, radius = badgeR + 2.8f * s, center = Offset(badgeCx, badgeCy))
                val orbTop = if (dark) Color(0xFF2B95FF) else Color(0xFF1F8FFF)
                val orbBot = if (dark) primary else Color(0xFF006EE6)
                drawCircle(
                    brush = Brush.verticalGradient(
                        colors = listOf(orbTop, orbBot),
                        startY = badgeCy - badgeR,
                        endY = badgeCy + badgeR,
                    ),
                    radius = badgeR,
                    center = Offset(badgeCx, badgeCy),
                )
                drawCircle(
                    brush = Brush.verticalGradient(
                        colors = listOf(Color(0x52FFFFFF), Color.Transparent),
                        startY = badgeCy - badgeR,
                        endY = badgeCy + badgeR,
                    ),
                    radius = badgeR - 0.6f * s,
                    center = Offset(badgeCx, badgeCy),
                    style = Stroke(width = 1.1f * s),
                )
                val plusHalf = 4.6f * s
                val plusW = 2.25f * s
                drawLine(
                    color = Color.White,
                    start = Offset(badgeCx - plusHalf, badgeCy),
                    end = Offset(badgeCx + plusHalf, badgeCy),
                    strokeWidth = plusW,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = Color.White,
                    start = Offset(badgeCx, badgeCy - plusHalf),
                    end = Offset(badgeCx, badgeCy + plusHalf),
                    strokeWidth = plusW,
                    cap = StrokeCap.Round,
                )
            }

            EmptyStateKind.RESULTS -> {
                // 1. Calm, ordered stacked output deck peeking straight above the primary card
                //    (echoes ic_tab_result.xml stacked output deck without tilt).
                val deck2Top = if (dark) Color(0xFF14171D) else Color(0xFFE0E4EC)
                drawRoundRect(
                    color = deck2Top,
                    topLeft = Offset(33f * s, 14.5f * s),
                    size = Size(44f * s, 18f * s),
                    cornerRadius = CornerRadius(9f * s, 9f * s),
                )
                drawRoundRect(
                    color = backCardBorder,
                    topLeft = Offset(33f * s, 14.5f * s),
                    size = Size(44f * s, 18f * s),
                    cornerRadius = CornerRadius(9f * s, 9f * s),
                    style = Stroke(width = 0.9f * s),
                )
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(backCardTop, backCardBot),
                        startY = 20f * s,
                        endY = 44f * s,
                    ),
                    topLeft = Offset(27.5f * s, 20f * s),
                    size = Size(55f * s, 24f * s),
                    cornerRadius = CornerRadius(12f * s, 12f * s),
                )
                drawRoundRect(
                    color = backCardBorder,
                    topLeft = Offset(27.5f * s, 20f * s),
                    size = Size(55f * s, 24f * s),
                    cornerRadius = CornerRadius(12f * s, 12f * s),
                    style = Stroke(width = 1.0f * s),
                )

                // 2. Primary frosted output card (exact locked silhouette & baseline).
                drawPrimaryGlassCard(
                    left = cardL, top = cardT, width = cardW, height = cardH, radius = cardR,
                    fillTop = frontCardTop, fillBot = frontCardBot,
                    rimTop = rimTop, rimMid = rimMid, rimBot = rimBot,
                    strokePx = 1.25f * s,
                )

                // 3. Structured output preview inside the card: miniature thumbnail + clean summary bars.
                val thL = 31.5f * s
                val thT = 36.5f * s
                val thS = 24f * s
                val thR = 6.5f * s
                clipShapePath.rewind()
                clipShapePath.addRoundRect(
                    RoundRect(Rect(thL, thT, thL + thS, thT + thS), CornerRadius(thR, thR)),
                )
                drawPath(path = clipShapePath, color = innerMatteBg)
                clipPath(clipShapePath) {
                    frontPeakPath.rewind()
                    frontPeakPath.moveTo(thL - 1f * s, thT + thS + 1f * s)
                    frontPeakPath.lineTo(thL + 8.5f * s, thT + 13.5f * s)
                    frontPeakPath.quadraticTo(thL + 10.2f * s, thT + 11.5f * s, thL + 11.9f * s, thT + 13.5f * s)
                    frontPeakPath.lineTo(thL + 16f * s, thT + 18.5f * s)
                    frontPeakPath.lineTo(thL + 19.2f * s, thT + 15f * s)
                    frontPeakPath.lineTo(thL + thS + 1f * s, thT + thS + 1f * s)
                    frontPeakPath.close()
                    drawPath(
                        path = frontPeakPath,
                        color = if (dark) Color(0x36FFFFFF) else Color(0x2C1E293B),
                    )
                    drawCircle(
                        color = if (dark) Color(0x88FFFFFF) else Color(0x661E293B),
                        radius = 2.1f * s,
                        center = Offset(thL + 16.5f * s, thT + 7.5f * s),
                    )
                }
                drawPath(
                    path = clipShapePath,
                    color = innerMatteBorder,
                    style = Stroke(width = 0.9f * s),
                )

                // Crisp skeleton metadata rows beside thumbnail (file title + lossless ratio cue).
                val barX = 61f * s
                val barPrimary = if (dark) Color(0x38FFFFFF) else Color(0x281E293B)
                val barSecondary = if (dark) Color(0x22FFFFFF) else Color(0x181E293B)
                val barAccent = primary.copy(alpha = if (dark) 0.42f else 0.34f)
                drawRoundRect(
                    color = barPrimary,
                    topLeft = Offset(barX, 40f * s),
                    size = Size(18f * s, 3.6f * s),
                    cornerRadius = CornerRadius(1.8f * s, 1.8f * s),
                )
                drawRoundRect(
                    color = barSecondary,
                    topLeft = Offset(barX, 47.5f * s),
                    size = Size(13f * s, 3.0f * s),
                    cornerRadius = CornerRadius(1.5f * s, 1.5f * s),
                )
                drawRoundRect(
                    color = barAccent,
                    topLeft = Offset(barX, 54.5f * s),
                    size = Size(9.5f * s, 3.0f * s),
                    cornerRadius = CornerRadius(1.5f * s, 1.5f * s),
                )

                // Hairline output footer bar echoing the export/share action strip.
                drawLine(
                    color = if (dark) Color(0x18FFFFFF) else Color(0x14000000),
                    start = Offset(31.5f * s, 69f * s),
                    end = Offset(69f * s, 69f * s),
                    strokeWidth = 1.0f * s,
                    cap = StrokeCap.Round,
                )
                drawRoundRect(
                    color = barSecondary,
                    topLeft = Offset(31.5f * s, 73.5f * s),
                    size = Size(15f * s, 2.8f * s),
                    cornerRadius = CornerRadius(1.4f * s, 1.4f * s),
                )
                drawRoundRect(
                    color = barSecondary,
                    topLeft = Offset(50.5f * s, 73.5f * s),
                    size = Size(11f * s, 2.8f * s),
                    cornerRadius = CornerRadius(1.4f * s, 1.4f * s),
                )

                // 4. Exact same cutout halo + calm frosted tonal check-seal (neutral empty tone).
                drawCircle(color = pageBg, radius = badgeR + 2.8f * s, center = Offset(badgeCx, badgeCy))
                val sealTop = if (dark) Color(0xFF333944) else Color(0xFFEAEEF5)
                val sealBot = if (dark) Color(0xFF252932) else Color(0xFFDCE2EC)
                drawCircle(
                    brush = Brush.verticalGradient(
                        colors = listOf(sealTop, sealBot),
                        startY = badgeCy - badgeR,
                        endY = badgeCy + badgeR,
                    ),
                    radius = badgeR,
                    center = Offset(badgeCx, badgeCy),
                )
                drawCircle(
                    brush = Brush.verticalGradient(
                        colors = listOf(rimTop, rimBot),
                        startY = badgeCy - badgeR,
                        endY = badgeCy + badgeR,
                    ),
                    radius = badgeR - 0.6f * s,
                    center = Offset(badgeCx, badgeCy),
                    style = Stroke(width = 1.1f * s),
                )
                checkPath.rewind()
                checkPath.moveTo(badgeCx - 4.4f * s, badgeCy + 0.2f * s)
                checkPath.lineTo(badgeCx - 1.3f * s, badgeCy + 3.4f * s)
                checkPath.lineTo(badgeCx + 4.7f * s, badgeCy - 3.1f * s)
                drawPath(
                    path = checkPath,
                    color = if (dark) Color(0xCCFFFFFF) else Color(0x8C1E293B),
                    style = Stroke(width = 2.25f * s, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
    }
}

private fun DrawScope.drawPrimaryGlassCard(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    radius: Float,
    fillTop: Color,
    fillBot: Color,
    rimTop: Color,
    rimMid: Color,
    rimBot: Color,
    strokePx: Float,
) {
    val cr = CornerRadius(radius, radius)
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(fillTop, fillBot),
            startY = top,
            endY = top + height,
        ),
        topLeft = Offset(left, top),
        size = Size(width, height),
        cornerRadius = cr,
    )
    // Subtle top inner glass specular sheen.
    drawRoundRect(
        brush = Brush.verticalGradient(
            0.0f to rimTop.copy(alpha = rimTop.alpha * 0.24f),
            0.35f to Color.Transparent,
            startY = top,
            endY = top + height,
        ),
        topLeft = Offset(left, top),
        size = Size(width, height),
        cornerRadius = cr,
    )
    val inset = strokePx * 0.5f
    drawRoundRect(
        brush = Brush.verticalGradient(
            0.0f to rimTop,
            0.42f to rimMid,
            1.0f to rimBot,
            startY = top,
            endY = top + height,
        ),
        topLeft = Offset(left + inset, top + inset),
        size = Size(width - strokePx, height - strokePx),
        cornerRadius = CornerRadius((radius - inset).coerceAtLeast(0f), (radius - inset).coerceAtLeast(0f)),
        style = Stroke(width = strokePx),
    )
}
