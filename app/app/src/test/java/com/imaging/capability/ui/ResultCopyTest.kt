package com.imaging.capability.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure JVM coverage for result copy shared by task cards and the result list. */
class ResultCopyTest {
    @Test fun previewLabelsMapFromConfigFileTags() {
        assertEquals("无损 JPEG XL 预览", previewModeDisplayLabel("jxl"))
        assertEquals("保留原始 JPEG 预览", previewModeDisplayLabel("keep"))
        assertEquals("移除内嵌预览", previewModeDisplayLabel("noprev"))
    }

    @Test fun previewLabelsMapFromPersistedTaskDisplayLabels() {
        // DngPipeline stores PreviewMode.label in TaskItem.previewModeUsed, not the file tag.
        assertEquals("无损 JPEG XL 预览", previewModeDisplayLabel("无损 JPEG XL 预览"))
        assertEquals("保留原始 JPEG 预览", previewModeDisplayLabel("保持不变"))
        assertEquals("移除内嵌预览", previewModeDisplayLabel("去除预览"))
    }

    @Test fun previewLabelKeepsUnknownValuesAndDefaultsSafely() {
        assertEquals("未来预览模式", previewModeDisplayLabel("未来预览模式"))
        assertEquals("保留原始 JPEG 预览", previewModeDisplayLabel(null))
        assertEquals("保留原始 JPEG 预览", previewModeDisplayLabel(""))
        assertEquals("保留原始 JPEG 预览", previewModeDisplayLabel("  "))
    }

    @Test fun restoreSuffixDescribesRestorationNotForwardDenoise() {
        assertEquals("", restoreResultSuffix(false))
        assertEquals(" · 已还原原始噪点", restoreResultSuffix(true))
    }

    @Test fun processConfigDefaultsToKeepOriginalPreview() {
        val base = com.imaging.capability.data.ProcessConfig()
        assertEquals(com.imaging.capability.data.PreviewMode.KEEP_ORIGINAL, base.previewMode)
        assertEquals("keep", base.modeTag())
        assertEquals("jxl", base.copy(previewMode = com.imaging.capability.data.PreviewMode.JXL_LOSSLESS).modeTag())
        assertEquals("restored_keep", base.copy(enableRestore = true).modeTag())
    }
}
