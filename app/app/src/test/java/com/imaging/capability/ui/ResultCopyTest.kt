package com.imaging.capability.ui

import com.imaging.capability.data.InputItem
import com.imaging.capability.data.ProcessConfig
import com.imaging.capability.data.RestoreMode
import com.imaging.capability.data.TaskItem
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

    @Test fun resultDistinguishesRestoredPreviewFromRestoredPixels() {
        val compressed = TaskItem("1", InputItem("photo", "photo.dng", 200), ProcessConfig(),
            detailReport = "mode=1")
        assertEquals("已去噪并压缩", compressed.resultLabel())
        fun restored(mode: RestoreMode) = compressed.copy(
            config = compressed.config.forRestore(mode), restoreDone = mode.noise)
        assertEquals("已恢复相册预览", restored(RestoreMode.PREVIEW).resultLabel())
        assertEquals("已还原原始噪点", restored(RestoreMode.ORIGINAL).resultLabel())
        assertEquals("已还原预览和噪点", restored(RestoreMode.BOTH).resultLabel())
    }

    @Test fun processConfigDefaultsToKeepOriginalPreview() {
        val base = com.imaging.capability.data.ProcessConfig()
        assertEquals(com.imaging.capability.data.PreviewMode.KEEP_ORIGINAL, base.previewMode)
        assertEquals("keep", base.modeTag())
        assertEquals("jxl", base.copy(previewMode = com.imaging.capability.data.PreviewMode.JXL_LOSSLESS).modeTag())
        assertEquals("restored_keep", base.copy(enableRestore = true).modeTag())
    }

    @Test fun outputStorageSummarizesDcimCameraAndFallbackPaths() {
        assertEquals(
            "DCIM/Camera",
            com.imaging.capability.engine.OutputStorage.locationSummary(
                "/storage/emulated/0/DCIM/Camera/IMG20261226_keep.dng",
                "content://media/external/images/media/42",
            ),
        )
        assertEquals(
            "DCIM/Camera",
            com.imaging.capability.engine.OutputStorage.locationSummary(
                null,
                "content://media/external/images/media/42",
            ),
        )
        assertEquals(
            "应用目录",
            com.imaging.capability.engine.OutputStorage.locationSummary(
                "/storage/emulated/0/Android/data/com.imaging.capability/files/RawJxl/IMG_keep.dng",
                null,
            ),
        )
        assertEquals(
            "IMG20261226_keep.dng",
            com.imaging.capability.engine.OutputStorage.displayName(
                "/storage/emulated/0/DCIM/Camera/IMG20261226_keep.dng",
                "IMG20261226.dng",
            ),
        )
    }

    @Test fun persistedPreviewModeMigratesLegacyDefaultOnceOnUpgrade() {
        assertEquals(
            com.imaging.capability.data.PreviewMode.KEEP_ORIGINAL,
            com.imaging.capability.data.JobRepository.migratePersistedPreviewMode("JXL_LOSSLESS", 1),
        )
        assertEquals(
            com.imaging.capability.data.PreviewMode.REMOVE,
            com.imaging.capability.data.JobRepository.migratePersistedPreviewMode("REMOVE", 1),
        )
        assertEquals(
            com.imaging.capability.data.PreviewMode.JXL_LOSSLESS,
            com.imaging.capability.data.JobRepository.migratePersistedPreviewMode("JXL_LOSSLESS", 2),
        )
    }

    @Test fun exifOrientationTransformHandlesPortraitAndFlips() {
        assertEquals(0f to false, com.imaging.capability.engine.DngPipeline.exifOrientationTransform(1))
        assertEquals(0f to true, com.imaging.capability.engine.DngPipeline.exifOrientationTransform(2))
        assertEquals(180f to false, com.imaging.capability.engine.DngPipeline.exifOrientationTransform(3))
        assertEquals(180f to true, com.imaging.capability.engine.DngPipeline.exifOrientationTransform(4))
        assertEquals(90f to true, com.imaging.capability.engine.DngPipeline.exifOrientationTransform(5))
        assertEquals(90f to false, com.imaging.capability.engine.DngPipeline.exifOrientationTransform(6))
        assertEquals(270f to true, com.imaging.capability.engine.DngPipeline.exifOrientationTransform(7))
        assertEquals(270f to false, com.imaging.capability.engine.DngPipeline.exifOrientationTransform(8))
    }
}
