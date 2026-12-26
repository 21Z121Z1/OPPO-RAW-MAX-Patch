package com.imaging.capability.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import com.imaging.capability.ui.theme.LocalCouiColors

// SVG paths in a 160 × 124 viewport. Parse once, then move the layers on the draw pass only.
private const val WINDOW = "M49 37H111Q122 37 122 48V94Q122 105 111 105H49Q38 105 38 94V48Q38 37 49 37Z"
private const val FAR_RIDGE = "M63 108L96 65Q101 59 107 65L126 84V108Z"
private const val NEAR_RIDGE = "M35 92L60 66Q65 61 70 66L112 108H35Z"

/** The same stack closes to compress and opens to restore. Animation can reverse mid-flight. */
@Composable
internal fun EmptyStateIllustration(modifier: Modifier, spread: () -> Float) {
    val dark = LocalCouiColors.current.isDark
    val window = remember { PathParser().parsePathString(WINDOW).toPath() }
    val far = remember { PathParser().parsePathString(FAR_RIDGE).toPath() }
    val near = remember { PathParser().parsePathString(NEAR_RIDGE).toPath() }
    val frame = if (dark) Color(0xFFCCCCCC) else Color.White
    val sky = if (dark) Color(0xFF404040) else Color(0xFFE1E1E1)
    val middle = if (dark) Color(0xFF707070) else Color(0xFFB5B5B5)
    val ink = if (dark) Color(0xFFA0A0A0) else Color(0xFF858585)
    val back = if (dark) Color(0xFF343434) else Color(0xFFD1D1D1)
    val paper = if (dark) Color(0xFF505050) else Color(0xFFBDBDBD)

    Canvas(modifier) {
        val s = minOf(size.width / 160f, size.height / 124f)
        val t = spread().coerceIn(0f, 1f)
        val pivot = Offset(80f, 91f)
        translate((size.width - 160f * s) / 2, (size.height - 124f * s) / 2) {
            scale(s, s, Offset.Zero) {
                rotate(-6f - 12f * t, pivot) {
                    drawRoundRect(back, Offset(30f, 18f - 3f * t), Size(96f, 80f), CornerRadius(17f))
                }
                rotate(5f + 11f * t, pivot) {
                    drawRoundRect(paper, Offset(34f, 23f - 4f * t), Size(96f, 80f), CornerRadius(17f))
                }
                drawRoundRect(frame, Offset(32f, 31f), Size(96f, 80f), CornerRadius(17f))
                clipPath(window) {
                    drawPath(window, sky)
                    drawCircle(frame, 7f, Offset(65f, 51f - 2f * t))
                    drawPath(far, middle)
                    drawPath(near, ink)
                }
                // Sparse grains leave the print as the stack opens. Nothing ticks at rest.
                repeat(12) { i ->
                    val u = ((t - (i % 4) * .05f) / .85f).coerceIn(0f, 1f)
                    val x = 112f + (20f + i * 11 % 25) * u
                    val y = 69f + (i * 17 % 61 - 26) * u
                    drawCircle(ink, (1f + i % 3 * .45f) * u, Offset(x, y), alpha = u * .82f)
                }
            }
        }
    }
}
