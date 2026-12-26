package com.imaging.capability.data

enum class PreviewMode(val label: String, val shortLabel: String, val fileTag: String, val description: String) {
    JXL_LOSSLESS(
        "无损 JPEG XL 预览",
        "JPEG XL 预览",
        "jxl",
        "主预览与 Gain Map 采用 JPEG 无损转码（JPEG Lossless Transcoding）：直接无损重压缩原 JPEG 量化 DCT 系数，不重新量化，可用 djxl / JxlDecoder 逐字节还原相机原 JPEG（含 Display P3 ICC、量化表、EXIF），保留 ISO 21496-1 与 XMP HDR 元数据；特殊 JPEG 变体自动回退像素级数学无损 JPEG XL 编码。内嵌预览以标准 JPEG XL 容器（Compression=52546）存放，老旧仅认 JPEG 预览的第三方相册可能不显示内嵌预览；RAW 本身始终为数学无损。"
    ),
    KEEP_ORIGINAL(
        "保持不变",
        "原样保留",
        "keep",
        "原封不动保留原始 IFD0 完整 JPEG strip 字节（Ultra HDR 场景下 100% 字节级保留主 JPEG + 拼接的 Gain Map JPEG + MPF / XMP / ISO 21496-1 APP2 / ICC）及原有 EXIF/色彩配置。"
    ),
    REMOVE(
        "去除预览",
        "去除预览",
        "noprev",
        "不内嵌预览 JPEG（RAW 自动提升到 IFD0，NewSubFileType=0），文件最小；注意去除预览会连同内嵌 JPEG 容器里的 Gain Map 一并去除（RAW 本身的 DNGPrivateData 另由独立开关控制）。"
    );

    companion object {
        fun fromNameOrDefault(name: String?): PreviewMode =
            entries.firstOrNull { it.name == name } ?: KEEP_ORIGINAL
    }
}

/** A null mode preserves the existing conversion and legacy restore contract for queued jobs. */
enum class RestoreMode(val preview: Boolean, val noise: Boolean, val fileTag: String) {
    NONE(false, false, ""),
    PREVIEW(true, false, "preview"),
    ORIGINAL(false, true, "original"),
    BOTH(true, true, "restored");

    companion object {
        fun fromName(name: String?) = entries.firstOrNull { it.name == name }
        fun of(preview: Boolean, noise: Boolean) = entries.first { it.preview == preview && it.noise == noise }
    }
}

data class ProcessConfig(
    val enableRestore: Boolean = false,
    val previewMode: PreviewMode = PreviewMode.KEEP_ORIGINAL,
    val encodeGainMapToJxl: Boolean = true,
    val keepPrivateData: Boolean = true,
    val effort: Int = 1,
    val useRifCif2: Boolean = true,
    val enableLiveActivity: Boolean = true,
    val skipIfMissingPayload: Boolean = false,
    val restoreMode: RestoreMode? = null,
) {
    fun forRestore(mode: RestoreMode) = copy(
        restoreMode = mode,
        enableRestore = mode.noise,
        skipIfMissingPayload = false,
        previewMode = PreviewMode.KEEP_ORIGINAL,
        keepPrivateData = !mode.noise,
    )

    fun modeTag(): String {
        val r = if (enableRestore) "restored_" else ""
        return r + previewMode.fileTag
    }

    companion object {
        val DEFAULT = ProcessConfig()
    }
}

data class InputItem(
    val uriString: String,
    val displayName: String,
    val sizeBytes: Long,
    val addedAt: Long = System.currentTimeMillis(),
    val hasPrivateData: Boolean? = null,
    val hasUltraHdr: Boolean? = null,
    val thumbCachePath: String? = null,
)

data class TaskItem(
    val id: String,
    val input: InputItem,
    val config: ProcessConfig,
    val status: Status = Status.QUEUED,
    val phase: String = "排队中",
    val overallPercent: Int = 0,
    val phasePercent: Float = 0f,
    val speedText: String = "",
    val error: String? = null,
    val errorCode: Int? = null,
    val outputPath: String? = null,
    val outputUri: String? = null,
    val originalBytes: Long = input.sizeBytes,
    val outputBytes: Long = 0,
    val restoreDone: Boolean = false,
    val restoreSha256: String? = null,
    val previewModeUsed: String? = null,
    val hdrSummary: String = "",
    val detailReport: String = "",
    val thumbCachePath: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
) {
    enum class Status { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

    val isTerminal: Boolean
        get() = status == Status.DONE || status == Status.FAILED || status == Status.CANCELLED

    val ratioText: String
        get() = if (originalBytes <= 0 || outputBytes <= 0) "" else {
            val delta = (1.0 - outputBytes.toDouble() / originalBytes.toDouble()) * 100.0
            String.format(java.util.Locale.US, "%.1f%%", kotlin.math.abs(delta))
        }

    /** Unambiguous size change label: negative compression deltas never masquerade as "savings". */
    val sizeChangeLabel: String
        get() {
            if (originalBytes <= 0 || outputBytes <= 0) return ""
            val deltaPct = (1.0 - outputBytes.toDouble() / originalBytes.toDouble()) * 100.0
            val absStr = String.format(java.util.Locale.US, "%.1f%%", kotlin.math.abs(deltaPct))
            return when {
                deltaPct > 0.05 -> "减小 $absStr"
                deltaPct < -0.05 -> "增大 $absStr"
                else -> "体积不变"
            }
        }
}

/**
 * Strips developer error prefixes / tag numbers / API abbreviations from user-visible failure text.
 * Full stack traces and raw codes remain in Logcat and the detail report only.
 */
fun userFacingErrorMessage(t: Throwable): String = when (t) {
    is io.rawjxl.RawJxlException -> sanitizeUserError(t.message)
    is java.io.IOException, is SecurityException -> sanitizeUserError(t.message)
    else -> "处理未完成，请重试"
}

fun sanitizeUserError(raw: String?): String {
    var s = raw.orEmpty()
        .replace(Regex("^rawjxl error -?\\d+:\\s*"), "")
        .replace("DNGPrivateData (tag 50740) RawMax 恢复载荷", "原始噪点还原数据")
        .replace("DNGPrivateData (tag 50740) 恢复载荷", "原始噪点还原数据")
        .replace("（SAF/Photo Picker 临时授权过期）", "")
        .trim()
    if (s.contains(Regex("^[a-zA-Z0-9_.]+Exception"))) s = ""
    return s.ifBlank { "处理未完成，请重试" }
}
