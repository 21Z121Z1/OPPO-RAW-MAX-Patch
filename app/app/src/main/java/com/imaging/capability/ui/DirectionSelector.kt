package com.imaging.capability.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.imaging.capability.data.PreviewMode
import com.imaging.capability.data.ProcessConfig
import com.imaging.capability.data.RestoreMode
import com.imaging.capability.ui.components.CouiChipTabs
import com.imaging.capability.ui.components.GalleryGroupCard
import com.imaging.capability.ui.components.GallerySwitchRow
import com.imaging.capability.ui.components.EmptyStateIllustration
import com.imaging.capability.ui.theme.CouiType
import com.imaging.capability.ui.theme.LocalCouiColors
import com.imaging.capability.ui.theme.TypeScale

/** Same workbench and queue in both directions. Only the operation for newly started items changes. */
@Composable
internal fun DirectionSelector(
    restoring: Boolean,
    config: ProcessConfig,
    empty: Boolean,
    onPreviewMode: (PreviewMode) -> Unit,
    onRestoreMode: (RestoreMode) -> Unit,
    onImport: () -> Unit,
) {
    val colors = LocalCouiColors.current
    val mode = config.restoreMode ?: RestoreMode.PREVIEW
    val previews = listOfNotNull(PreviewMode.KEEP_ORIGINAL, PreviewMode.JXL_LOSSLESS,
        PreviewMode.REMOVE.takeIf { config.previewMode == it })
    val title = if (restoring) "还原照片" else "压缩 DNG"
    val hint = when {
        restoring && mode == RestoreMode.NONE -> "请至少选择一项"
        restoring && mode == RestoreMode.BOTH -> "把相册预览和原始 RAW 数据存入同一个 DNG 文件"
        restoring && mode == RestoreMode.ORIGINAL -> "还原拍摄时的 RAW 数据，保留现有预览"
        restoring -> "仅恢复相册预览，保留 RAW 的去噪效果"
        config.previewMode == PreviewMode.REMOVE ->
            "预览和 HDR 增益图会一并移除，之后无法恢复"
        config.previewMode == PreviewMode.JXL_LOSSLESS ->
            if (config.encodeGainMapToJxl) "用 JPEG\u00a0XL 压缩预览，进一步节省空间\n部分相册无法显示，可在「还原」中恢复"
            else "相册可能无法显示 JPEG\u00a0XL 预览\n当前设置会移除 HDR 增益图，之后无法恢复"
        empty -> "去除 RAW\u00a0Max 添加的噪点\n用 JPEG\u00a0XL 无损压缩，保留相册预览"
        else -> "无损压缩去噪后的 RAW 数据，保留 JPEG 预览"
    }
    val spread = remember { Animatable(if (restoring) 0f else 1f) }
    LaunchedEffect(restoring) {
        spread.animateTo(if (restoring) 1f else 0f, tween(810, easing = FastOutSlowInEasing))
    }
    Column(
        Modifier.fillMaxWidth().animateContentSize(spring(dampingRatio = .9f, stiffness = 320f)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (empty) {
            val h = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp
            Spacer(Modifier.height((h * .17f - 55f).coerceIn(4f, 110f).dp))
            EmptyStateIllustration(
                Modifier.size(160.dp, 124.dp)
                    .clickable(role = Role.Button, onClickLabel = "添加照片", onClick = onImport),
                spread = { spread.value },
            )
            Spacer(Modifier.height(14.dp))
        } else Spacer(Modifier.height(12.dp))
        AnimatedContent(
            targetState = title to hint, label = "operation",
            transitionSpec = {
                (fadeIn(tween(210, 45)) + slideInVertically(tween(260)) { it / 9 })
                    .togetherWith(fadeOut(tween(120)) + slideOutVertically(tween(155)) { -it / 12 })
            },
        ) { copy ->
            Column(Modifier.widthIn(max = 440.dp).fillMaxWidth().padding(horizontal = if (empty) 12.dp else 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (empty) {
                    Text(copy.first, style = CouiType.displayXs, color = colors.labelPrimary, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(8.dp))
                }
                Text(TypeScale.formatMixedText(copy.second), style = if (empty) CouiType.dialogBody.copy(lineBreak = LineBreak.Heading) else CouiType.proseBalanced,
                    color = colors.labelSecondary, textAlign = TextAlign.Center)
            }
        }
        Spacer(Modifier.height(if (empty) 24.dp else 14.dp))
        val row = Modifier.padding(horizontal = if (empty) 18.dp else 0.dp)
        if (restoring) {
            GalleryGroupCard(Modifier.fillMaxWidth()) {
                GallerySwitchRow(
                    title = "恢复 JPEG 预览",
                    subtitle = "让相册重新显示照片",
                    checked = mode.preview,
                    onCheckedChange = { onRestoreMode(RestoreMode.of(it, mode.noise)) },
                )
                GallerySwitchRow(
                    title = "还原原始噪点",
                    subtitle = "需要压缩时保留的还原数据",
                    checked = mode.noise,
                    onCheckedChange = { onRestoreMode(RestoreMode.of(mode.preview, it)) },
                )
            }
        } else {
            CouiChipTabs(previews.map { when (it) {
                PreviewMode.KEEP_ORIGINAL -> "日常使用"
                PreviewMode.JXL_LOSSLESS -> "压缩归档"
                PreviewMode.REMOVE -> "无预览"
            } }, previews.indexOf(config.previewMode), { onPreviewMode(previews[it]) }, row, expand = true)
        }
        if (!restoring && !config.keepPrivateData) {
            Text("未保留还原数据，去噪后无法恢复原始噪点", style = CouiType.proseBalanced,
                color = colors.error, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 12.dp))
        }
        if (empty) {
            Text("轻点右下角的 ＋ 添加 DNG 文件", style = CouiType.proseBalanced, color = colors.labelSecondary,
                modifier = Modifier.padding(top = 22.dp, bottom = 12.dp), textAlign = TextAlign.Center)
        }
    }
}
