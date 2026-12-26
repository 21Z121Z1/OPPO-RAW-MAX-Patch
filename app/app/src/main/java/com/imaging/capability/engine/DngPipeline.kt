package com.imaging.capability.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.imaging.capability.data.JobRepository
import com.imaging.capability.data.PreviewMode
import com.imaging.capability.data.TaskItem
import com.imaging.capability.data.RestoreMode
import io.rawjxl.RawJxl
import io.rawjxl.RawJxlException
import io.rawjxl.RawJxlExt
import io.rawjxl.RawJxlJt
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CancellationException

/**
 * End-to-end DNG -> DNG 1.7.1 JPEG XL pipeline integrating:
 *  - Optional OPPO RawMax bit-exact reverse denoise (--restore) with orig_sha SHA-256 verification
 *  - Default forward OPPO reversible denoise (auto profile matching + self-verify; falls back cleanly to clean==orig)
 *    plus RMAXBAY2 recovery payload in DNGPrivateData (tag 50740) so orig is bit-exact recoverable
 *  - Lossless JPEG XL RAW encoding (self-developed v7-fast math coder, JXLDistance=0, Adobe NewRawImageDigest)
 *  - Embedded JPEG preview tri-state: JXL_LOSSLESS / KEEP_ORIGINAL / REMOVE
 *  - JXL_LOSSLESS HDR preservation: primary & Gain Map JPEGs use JPEG Lossless Transcoding
 *    (VarDCT coefficient-level recompression + jbrd, restoring byte-identical original JPEGs),
 *    embedded as single-tile JPEG XL containers with ISO 21496-1 metadata (tag 52557), XMP & Display P3 ICC;
 *    unsupported JPEG variants fall back cleanly to pixel-space lossless JPEG XL.
 */
object DngPipeline {

    fun interface ProgressReporter {
        fun onProgress(phase: String, overallPercent: Int, phasePercent: Float, speedText: String)
    }

    private class GainMapPending(
        val jxlBytes: ByteArray,
        val width: Int,
        val height: Int,
        val spp: Int,
        val isoPayload: ByteArray?,
        val gmXmp: ByteArray?,
        val gmIcc: ByteArray?,
        val note: String,
    )

    private class PipelineNote(val text: String, val isWarning: Boolean = false)

    fun processOne(context: Context, task: TaskItem, reporter: ProgressReporter, isCancelled: () -> Boolean): TaskItem {
        val t0 = System.currentTimeMillis()
        val repo = (context.applicationContext as com.imaging.capability.RawJxlApp).repo
        val notes = arrayListOf<PipelineNote>()
        val report = StringBuilder()
        val inputSize = task.input.sizeBytes

        // Stage URI into local regular file for reliable positional pread() by core C++ library
        reporter.onProgress("读取 DNG 文件", 1, 0f, "")
        val stagingDir = File(context.filesDir, "staging").apply { mkdirs() }
        val stagingFile = File(stagingDir, "in_${task.id}.dng")

        var thumbOutPath: String? = task.input.thumbCachePath
        var previewSummary = ""
        var hdrSummary = ""
        val mode = task.config.restoreMode
        if (mode == RestoreMode.NONE) throw RawJxlException(-7, "请至少选择一项要还原的内容。")
        val recoverNoise = mode?.noise ?: task.config.enableRestore
        var ljpeg = mode?.noise == true
        var archivedImage: RawJxl.ImageBlob? = null
        var gmPending: GainMapPending? = null
        val previewMode = if (mode != null) PreviewMode.KEEP_ORIGINAL else task.config.previewMode
        var recoveredPreview = false
        var restoreDone = false
        var restoreSha: String? = null
        var outputBytes = 0L
        var outputPath: String? = null
        var outputUri: String? = null
        var outFileToCleanup: File? = null
        var publishedToGallery = false
        var succeeded = false

        try {
            copyUriToFile(context, Uri.parse(task.input.uriString), stagingFile)
            val inFileSize = stagingFile.length()
            report.appendLine("输入: ${task.input.displayName}")
            report.appendLine("原始大小: ${fmtBytes(inFileSize.toLong())}")
            ensureNotCancelled(isCancelled)

            var workingPixels: ShortArray
            var width = 0
            var height = 0
            var tagBundle: RawJxl.TagBundle? = null
            var payloadForRestore: ByteArray? = null
            var selectedIfd0Jpeg: RawJxl.OwnedPreview? = null
            var split: UltraHdrJpeg.UltraHdrSplit? = null
            var bpsTag = 16
            var photometricRaw = 32803
            var inputSampleFormat = 1
            val inputRawInIfd0: Boolean

            val inPfd = ParcelFileDescriptor.open(stagingFile, ParcelFileDescriptor.MODE_READ_ONLY)
            val fd = inPfd.detachFd()
            try {
                val info = RawJxl.inspectFd(fd)
                inputRawInIfd0 = info.rawIsIfd0
                width = info.width
                height = info.height
                bpsTag = if (info.bitsPerSample in 8..16) info.bitsPerSample else 16
                photometricRaw = info.photometric
                inputSampleFormat = info.sampleFormat
                report.appendLine("源 RAW 信息: ${width}×${height}, Compression=${info.compression}, SampleFormat=${info.sampleFormat}, Photometric=${info.photometric}, BPS=$bpsTag, tile=${info.tileWidth}×${info.tileLength}, rawInIFD0=${info.rawIsIfd0}, hasPrivateData=${info.hasPrivateData}")

                // A previous noise-only restore can leave JPEG XL previews on LJPEG RAW.
                if (mode == RestoreMode.PREVIEW && info.compression == 7) ljpeg = true
                else if (mode != null && info.compression != 52546) {
                    throw RawJxlException(-7, "请选择压缩后的 DNG 文件。相机原片可在「压缩」中处理。")
                }
                if (info.compression == 52546 && mode == null && !recoverNoise) {
                    throw RawJxlException(-7, "这个 DNG 文件已用 JPEG XL 压缩。请切换到「还原」恢复预览或噪点。")
                }

                // Read metadata & private payload while fd open
                tagBundle = RawJxl.collectTagsFd(fd)
                if (info.hasPrivateData) {
                    payloadForRestore = try { RawJxl.readPrivateFd(fd) } catch (e: RawJxlException) {
                        if (mode != null) throw e
                        null
                    }
                }

                // Handle restore prerequisites before heavy Bayer decode
                if (recoverNoise && payloadForRestore == null) {
                    if (mode?.noise == true) {
                        throw RawJxlException(-5, "这个 DNG 文件未保留还原数据，无法还原原始噪点。")
                    }
                    if (task.config.skipIfMissingPayload) {
                        notes.add(PipelineNote("未找到 DNGPrivateData (tag 50740) 恢复载荷，按设置跳过还原原始噪点，继续正常转换", true))
                    } else {
                        throw RawJxlException(-5, "这个 DNG 文件未保留还原数据。请关闭「还原原始噪点」后重试。")
                    }
                }

                // Extract previews (pure byte arrays; no large pixel decode yet)
                val previews = if (mode != null) RawJxl.extractPreviewsFd(fd) else
                    try { RawJxl.extractPreviewsFd(fd) } catch (_: Exception) { emptyArray<RawJxl.OwnedPreview>() }
                selectedIfd0Jpeg = previews.firstOrNull { it.sourceKind == 0 && it.compression == 7 }
                    ?: previews.filter { it.compression == 7 }.maxByOrNull { it.width.toLong() * it.height.toLong() }

                val archived = previews.firstOrNull { it.sourceKind == 0 && it.compression == 52546 }
                if (mode?.preview == true && archived != null) {
                    reporter.onProgress("恢复相册预览", 5, 0f, "JPEG")
                    selectedIfd0Jpeg = restorePreview(archived, previews)
                    recoveredPreview = true
                } else if (mode?.preview == true && selectedIfd0Jpeg == null) {
                    throw RawJxlException(-7, "预览已移除，无法找回。可关闭「恢复 JPEG 预览」，单独还原原始噪点。")
                } else if (mode == RestoreMode.PREVIEW) {
                    throw RawJxlException(-7, "这张照片已包含 JPEG 预览，无需重复还原。")
                } else if (mode == RestoreMode.ORIGINAL && archived != null) {
                    // Keep both compressed codestreams byte-for-byte. Never make noise recovery
                    // depend on whether the preview has JPEG reconstruction data.
                    val off = TiffSubIfdInjector.readFirstIfdOffset(stagingFile)
                    val tags = TiffSubIfdInjector.readIfdScalarLongs(stagingFile, off, setOf(258, 262, 277))
                    archivedImage = RawJxl.ImageBlob(archived.width, archived.height,
                        tags[258]?.firstOrNull()?.toInt() ?: 8, 52546,
                        tags[277]?.firstOrNull()?.toInt() ?: 3, tags[262]?.firstOrNull()?.toInt() ?: 2, 1, archived.bytes)
                    gmPending = preservedGainMap(stagingFile, previews.filter { it !== archived })
                    selectedIfd0Jpeg = null
                }
                if (selectedIfd0Jpeg != null) {
                    try {
                        val s = UltraHdrJpeg.splitStrip(selectedIfd0Jpeg!!.bytes)
                        split = s
                        report.appendLine("IFD0 预览 strip: ${selectedIfd0Jpeg!!.width}×${selectedIfd0Jpeg!!.height}, 共 ${fmtBytes(s.lengthBytes().toLong())}, 主 JPEG EOI 长 ${fmtBytes(s.primaryJpeg.size.toLong())}, Gain Map: ${if (s.gainMapJpeg != null) "${s.gainMapWidth}×${s.gainMapHeight} (${fmtBytes(s.gainMapJpeg!!.size.toLong())}) 来源=${s.gainMapSource}" else "无"}")
                    } catch (e: Exception) {
                        notes.add(PipelineNote("解析内嵌 JPEG 结构遇到非标准布局（${e.message}），将按基础预览模式安全处理", true))
                    }
                }

                reporter.onProgress("读取 RAW 数据", 8, 5f, "")
                ensureNotCancelled(isCancelled)
                val rawImg = RawJxl.readRawAnyFd(fd)
                workingPixels = rawImg.pixels
                inputSampleFormat = rawImg.sampleFormat
                val fmtLabel = if (inputSampleFormat == 3) "IEEE FP16 Bayer" else "uint16 Bayer"
                report.appendLine("RAW 解码完成: ${fmtBytes((width.toLong() * height * 2L))} $fmtLabel 原始像素")
            } finally {
                try { RawJxl.closeFd(fd) } catch (_: Throwable) {}
                try { inPfd.close() } catch (_: Throwable) {}
            }

            // Step 2: Optional OPPO reverse denoise (--restore direction; supports both uint16 and FP16 JPEG XL DNGs)
            if (recoverNoise && payloadForRestore != null) {
                ensureNotCancelled(isCancelled)
                reporter.onProgress("还原原始噪点", 24, 10f, "校验数据完整性")
                val restoreStart = System.currentTimeMillis()
                val rr = if (inputSampleFormat == 3) {
                    RawJxl.oppoRestoreFp16(workingPixels, width, height, payloadForRestore!!)
                } else {
                    RawJxl.oppoRestore(workingPixels, width, height, payloadForRestore!!)
                }
                workingPixels = rr.originalBayer // old clean array eligible for GC
                restoreDone = true
                restoreSha = rr.sha256Hex
                val dt = (System.currentTimeMillis() - restoreStart) / 1000.0
                val srcKind = if (inputSampleFormat == 3) "FP16 无损 JPEG XL" else "16 位整数"
                report.appendLine("还原原始噪点 ($srcKind → 原始 uint16 Bayer): 成功 (${String.format(Locale.US, "%.2f", dt)} s)；orig_sha SHA-256 校验通过: $restoreSha")
                check(rr.originalBayer.size == width * height) { "restore output pixel count mismatch" }
                if (ljpeg) {
                    notes.add(PipelineNote("已还原相机原始像素并使用 LJPEG 无损压缩。", false))
                } else if (!task.config.keepPrivateData) {
                    notes.add(PipelineNote("已还原为原始 Bayer，且已按你的设置移除 DNGPrivateData 恢复载荷", false))
                }
            } else if (!recoverNoise && mode == null) {
                reporter.onProgress("检查 RAW 数据", 26, 0f, "")
            }

            ensureNotCancelled(isCancelled)

            // Step 2.5: Forward reversible denoise (cross-device auto noise-field + RGB fit + default FP16 shadow precision)
            var effectivePrivate: ByteArray? = null
            // Without a successful restore the ShortArray contains half-float bit patterns,
            // not integer Bayer samples. Repack those bits without inventing a recovery payload.
            val preserveFp16 = inputSampleFormat == 3 && !restoreDone
            var outputIsFp16 = preserveFp16
            val copySamples = mode != null && !restoreDone
            if (preserveFp16) {
                // The FP16 writer always declares normalized samples (WhiteLevel = 1).
                val whiteLevel = tagFirstInt(findTagRawThenIfd0(tagBundle, 50717)) ?: 1
                if (whiteLevel != 1) {
                    throw RawJxlException(-7, "无法无损保留该浮点 RAW 的白电平，已停止写入。")
                }
            }
            if (copySamples || preserveFp16) {
                // Preview restoration must not denoise a second time or detach the payload.
                effectivePrivate = payloadForRestore
                if (mode == null) report.appendLine("跳过还原原始噪点，保留 FP16 像素。")
                report.appendLine("保留原有 RAW 采样及其还原数据，未执行二次去噪。")
            } else if (restoreDone) {
                if (ljpeg) {
                    effectivePrivate = null
                } else if (task.config.keepPrivateData) {
                    ensureNotCancelled(isCancelled)
                    val idStart = System.currentTimeMillis()
                    val idDen = RawJxl.oppoDenoise(
                        workingPixels, width, height,
                        RawJxl.DenoiseOptions(forceGen = "OTHER", skipSelfVerify = false),
                    )
                    workingPixels = idDen.clean
                    effectivePrivate = idDen.payload
                    val dt = (System.currentTimeMillis() - idStart) / 1000.0
                    report.appendLine("已写入自洽的恒等恢复载荷 (mode=0, clean==orig, ${fmtBytes(effectivePrivate!!.size.toLong())}，自验耗时 ${String.format(Locale.US, "%.2f", dt)} s)：保证 DNGPrivateData 与实际存储的 orig 像素严格配对（旧版直接保留 clean->orig 载荷会导致像素与载荷错位）")
                } else {
                    notes.add(PipelineNote("已还原为原始 Bayer 且 keepPrivateData=false，未写入 tag 50740", false))
                }
            } else if (photometricRaw == 32803 || findTag(rawTagsList(tagBundle), 33422) != null) {
                ensureNotCancelled(isCancelled)
                reporter.onProgress("去除额外噪点", 27, 5f, "")
                val denOpts = buildDenoiseOptionsFromTags(tagBundle)
                val denStart = System.currentTimeMillis()
                var denInfo: RawJxl.DenoiseInfo? = null
                var denPayload: ByteArray? = null
                try {
                    val denFp = RawJxl.oppoDenoiseFp16(workingPixels, width, height, denOpts)
                    workingPixels = denFp.pixels
                    outputIsFp16 = denFp.isFp16
                    denPayload = denFp.payload
                    denInfo = denFp.info
                } catch (e: Exception) {
                    notes.add(PipelineNote("正向可逆降噪异常（${e.message}），已安全回退为原始 Bayer 直接 JPEG XL 数学无损压缩", true))
                    outputIsFp16 = false
                    denInfo = null
                    denPayload = null
                }
                val dt = (System.currentTimeMillis() - denStart) / 1000.0
                if (denInfo != null) {
                    val reasonNames = mapOf(
                        0 to "模型命中", 1 to "尺寸不符", 2 to "非支持机型", 3 to "黑电平模型不匹配",
                        4 to "相位预检未过", 5 to "低相关 corr<0.08", 6 to "跨机型 RGB 拟合未通过留出校验", 7 to "自验保护回退",
                    )
                    val sinNames = mapOf(0 to "IEEE32", 1 to "Adreno840", 2 to "Mali", 3 to "X7U-Adreno750")
                    val sinName = sinNames[denInfo.sinId] ?: "sin#${denInfo.sinId}"
                    val modeDesc = when {
                        denInfo.mode == 1 && denInfo.profileTag == "frame_rgb" -> "跨机型本帧拟合去噪 ($sinName)"
                        denInfo.mode == 1 -> "预设模型去噪 ($sinName)"
                        denInfo.mode == 2 -> "field 相位模型降噪 ($sinName)"
                        else -> "仅压缩，未执行降噪"
                    }
                    val payloadFmtDesc = if (outputIsFp16) "RMAXFP16 两阶段紧凑载荷" else "RMAXBAY2 载荷"
                    val denLine = "正向可逆降噪: mode=${denInfo.mode} ($modeDesc)，gen=${denInfo.gen} profile=${denInfo.profileTag}，" +
                        "sin=$sinName shift=${String.format(Locale.US, "%.2f", denInfo.shift)} corr=${String.format(Locale.US, "%.4f", denInfo.correlation)}，" +
                        "fallbackReason=${denInfo.fallbackReason} (${reasonNames[denInfo.fallbackReason] ?: "其他"})，" +
                        "耗时 ${String.format(Locale.US, "%.2f", dt)} s（含库内逐 bit 还原自验），$payloadFmtDesc ${fmtBytes(denInfo.payloadSize)}，改动像素 ${denInfo.diffPixels}"
                    report.appendLine(denLine)
                    if (denInfo.mode == 0) {
                        notes.add(PipelineNote("仅压缩，未执行降噪（${reasonNames[denInfo.fallbackReason] ?: "未命中噪声模型"}）", true))
                    } else if (!outputIsFp16) {
                        notes.add(PipelineNote("本次降噪模式未产生亚整数暗部数据，已自动使用 16 位整数无损 JPEG XL 输出", false))
                    }
                    if (task.config.keepPrivateData) {
                        effectivePrivate = denPayload
                        if (outputIsFp16) {
                            report.appendLine("可逆边界说明: JPEG XL -d 0 对 FP16 暗部精细化样本严格无损；传感器原始噪声 orig 通过 FP16 样本 + tag 50740 RMAXFP16 紧凑载荷由 oppoRestoreFp16 逐 bit 还原")
                        } else {
                            report.appendLine("可逆边界说明: JPEG XL -d 0 对降噪后 clean 严格数学无损（官方 djxl 解码误差为 0）；传感器原始噪声 orig 通过 clean + tag 50740 载荷由 oppoRestore 逐 bit 还原")
                        }
                    } else {
                        effectivePrivate = null
                        if (denInfo.mode != 0) {
                            notes.add(PipelineNote("keepPrivateData=false 已按设置不写入降噪恢复载荷：输出为降噪后无损 JPEG XL，但不再附带恢复原始传感器噪声的载荷", true))
                        }
                    }
                } else {
                    effectivePrivate = null
                }
            } else {
                effectivePrivate = null
            }

            // Step 3: Build preview IFD & GainMap JPEG XL per preview mode
            var rawTags = tagBundle?.raw ?: emptyArray()
            if (restoreDone && inputSampleFormat == 3) {
                val fixedRaw = rawTags.filter { it.tag != 339 && it.tag != 50717 }.toMutableList()
                val wlBytes = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(65535).array()
                fixedRaw.add(RawJxl.Tag(50717, 4, wlBytes))
                rawTags = fixedRaw.toTypedArray()
            }
            val exifTags = tagBundle?.exif ?: emptyArray()
            // collectTagsFd stores RAW tags in the IFD0 list when there is no preview.
            // The writer merges that list last, so stale FP16 tags would override the restored uint16 format.
            val ifd0Tags = tagBundle?.ifd0 ?: emptyArray()
            val baseIfd0Tags = if (restoreDone && inputSampleFormat == 3 && inputRawInIfd0) {
                ifd0Tags.filterNot { it.tag == 339 || it.tag == 50717 }.toTypedArray()
            } else ifd0Tags

            var ifd0Image: RawJxl.ImageBlob? = null
            var ifd0ExtraTags: Array<RawJxl.Tag> = baseIfd0Tags
            var previewExtraTags: Array<RawJxl.Tag> = emptyArray()
            val s = split

            when (previewMode) {
                PreviewMode.JXL_LOSSLESS -> {
                    val jtOutcome = if (selectedIfd0Jpeg != null && s != null && s.isDisplayablePrimary) {
                        tryJpegTranscodePreview(
                            s = s,
                            baseIfd0Tags = baseIfd0Tags,
                            encodeGainMap = task.config.encodeGainMapToJxl,
                            context = context,
                            taskId = task.id,
                            reporter = reporter,
                        )
                    } else null

                    if (jtOutcome != null) {
                        ifd0Image = jtOutcome.ifd0Image
                        ifd0ExtraTags = jtOutcome.ifd0Tags
                        previewExtraTags = emptyArray()
                        gmPending = jtOutcome.gmPending
                        previewSummary = jtOutcome.previewSummary
                        hdrSummary = jtOutcome.hdrSummary
                        jtOutcome.thumbPath?.let { thumbOutPath = it }
                        notes.addAll(jtOutcome.notes)
                        report.appendLine(jtOutcome.previewSummary)
                        if (gmPending != null || hdrSummary.isNotEmpty()) report.appendLine(hdrSummary)
                    } else if (selectedIfd0Jpeg != null && s != null && s.isDisplayablePrimary) {
                        reporter.onProgress("压缩内嵌预览图", 30, 0f, "无损 JPEG XL")
                        val pBytes = s.primaryJpeg
                        // Decode into standard sRGB so raw RGBA bytes encoded as sRGB JPEG XL match the declared sRGB colorspace
                        // (camera primary JPEG is Display P3; without explicit target colorSpace, raw bytes would be P3 values labeled sRGB).
                        val srgbSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
                        val opts = BitmapFactory.Options().apply {
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                            inPreferredColorSpace = srgbSpace
                            inScaled = false
                        }
                        val decoded = BitmapFactory.decodeByteArray(pBytes, 0, pBytes.size, opts)
                            ?: throw RawJxlException(-5, "BitmapFactory 无法解码内嵌主 JPEG 预览")

                        var pw = decoded.width
                        var ph = decoded.height
                        val bmp = if (decoded.config != Bitmap.Config.ARGB_8888) {
                            val c = decoded.copy(Bitmap.Config.ARGB_8888, false)
                            decoded.recycle()
                            c
                        } else decoded

                        val pJxlStart = System.currentTimeMillis()
                        val pJxl = RawJxlExt.encodeBitmapJxl(
                            bmp, 3,
                            task.config.effort.coerceIn(1, 2), 1, 0, -1, 1, false,
                        )
                        val encSec = (System.currentTimeMillis() - pJxlStart) / 1000.0
                        pw = bmp.width
                        ph = bmp.height

                        // Build lightweight result preview JPEG from decoded pixels for in-app viewing (since system gallery can't decode JPEG XL preview)
                        val thumbOrient = resolvePreviewOrientation(baseIfd0Tags, pBytes)
                        thumbOutPath = savePreviewThumb(bmp, context, task.id, thumbOrient) ?: thumbOutPath
                        bmp.recycle()

                        ifd0Image = RawJxl.ImageBlob(
                            width = pw, height = ph, bitsPerSample = 8, compression = 52546,
                            samplesPerPixel = 3, photometric = 2, newSubFileType = 1, data = pJxl,
                        )

                        // IFD0 extra tags: preserve camera matrix / model / orientation from original IFD0, avoid stale Display-P3 ICC or HDR ColorimetricReference mismatch on sRGB JPEG XL preview
                        val filteredIfd0 = baseIfd0Tags.filter { it.tag != 34675 && it.tag != 50879 && it.tag != 700 }.toMutableList()
                        // Orientation consistency: BitmapFactory does not apply EXIF rotation, so original SOF orientation matches original tag 274.
                        // Defensive check: if decoded bitmap dimension swapped vs SOF, force Orientation=1.
                        if (pw != s.primaryWidth || ph != s.primaryHeight) {
                            val idx = filteredIfd0.indexOfFirst { it.tag == 274 }
                            val orientTag = RawJxl.Tag(274, 3, byteArrayOf(1, 0))
                            if (idx >= 0) filteredIfd0[idx] = orientTag else filteredIfd0.add(orientTag)
                            notes.add(PipelineNote("预览解码尺寸与原 SOF 存在交换，已同步将 Orientation 设为 1", true))
                        }
                        // Clean XMP: strip JPEG Container:Directory & hdrgm version pointers, keep standard XMP fields
                        val cleanXmp: ByteArray? = s.primaryXmp?.let { UltraHdrJpeg.cleanPrimaryXmpForJxl(it) }
                        if (cleanXmp != null && cleanXmp.isNotEmpty()) {
                            filteredIfd0.add(RawJxl.Tag(700, 1, cleanXmp))
                        }
                        ifd0ExtraTags = filteredIfd0.toTypedArray()
                        previewExtraTags = emptyArray()

                        val pLine = "IFD0 主预览: RGB8 数学无损 JPEG XL ${pw}×${ph}（sRGB 色彩空间，解码后像素无损） (${fmtBytes(pJxl.size.toLong())}，编码耗时 ${String.format(Locale.US, "%.2f", encSec)} s)"

                        // HDR Gain Map -> lossless JPEG XL piGainMap SubIFD
                        if (task.config.encodeGainMapToJxl && s.gainMapJpeg != null) {
                            ensureNotCancelled(isCancelled)
                            reporter.onProgress("压缩 HDR 增益图", 42, 0f, "保留高动态范围")
                            val gmDecoded = BitmapFactory.decodeByteArray(s.gainMapJpeg!!, 0, s.gainMapJpeg!!.size, opts)
                                ?: throw RawJxlException(-5, "Gain Map JPEG 解码失败")
                            val gmBmp = if (gmDecoded.config != Bitmap.Config.ARGB_8888) {
                                val c = gmDecoded.copy(Bitmap.Config.ARGB_8888, false)
                                gmDecoded.recycle()
                                c
                            } else gmDecoded

                            val isoSummary = UltraHdrJpeg.parseIsoSummary(s.isoPayload)
                            val gmSpp = when {
                                isoSummary != null -> if (isoSummary.isMultiChannel) 3 else 1
                                else -> 3 // Without ISO metadata to declare channel count, preserve all 3 decoded channels losslessly
                            }
                            val gmJxl = RawJxlExt.encodeBitmapJxl(
                                gmBmp, gmSpp,
                                task.config.effort.coerceIn(1, 2), 1, 0, -1, 1, false,
                            )
                            val gw = gmBmp.width
                            val gh = gmBmp.height
                            gmBmp.recycle()

                            val isoDesc = if (s.isoPayload != null) {
                                val hs = if (isoSummary?.alternateHdrHeadroom != null) String.format(Locale.US, " (alternate HDR headroom=%.5f, isMultichannel=${isoSummary.isMultiChannel})", isoSummary.alternateHdrHeadroom) else ""
                                "${s.isoPayload.size} B 原样写入 tag 52557 (ttUndefined)$hs"
                            } else {
                                "未找到 >=21B 的完整 ISO 21496-1 GainMapMetadata 块（可能仅有 4B 版本头），未写 tag 52557；GM 像素与可用 XMP/ICC 仍已保留"
                            }
                            notes.add(PipelineNote(isoDesc, s.isoPayload == null))

                            val gmLine = "HDR Gain Map: 原 ${s.gainMapWidth}×${s.gainMapHeight} JPEG (${fmtBytes(s.gainMapJpeg!!.size.toLong())}) → 无损 JPEG XL " +
                                (if (gmSpp == 1) "Gray8" else "RGB8") + " ${gw}×${gh} (${fmtBytes(gmJxl.size.toLong())})，挂载为 SubIFD (NewSubFileType=33 sfPreviewGainMap, Photometric=52553 piGainMap, Compression=52546)，$isoDesc" +
                                (if (s.gmXmp != null && s.gmXmp.isNotEmpty()) "，保留 GM XMP (${s.gmXmp.size} B)" else "") +
                                (if (s.gmIcc != null && s.gmIcc.isNotEmpty()) "，保留 GM ICC (${s.gmIcc.size} B)" else "")

                            previewSummary = pLine
                            hdrSummary = gmLine
                            gmPending = GainMapPending(gmJxl, gw, gh, gmSpp, s.isoPayload, s.gmXmp, s.gmIcc, gmLine)
                            report.appendLine(pLine)
                            report.appendLine(gmLine)
                        } else {
                            previewSummary = pLine + (if (s.gainMapJpeg != null) "（HDR Gain Map 转 JPEG XL 开关已关闭，未内嵌 Gain Map）" else "（源图无内嵌 Gain Map）")
                            hdrSummary = if (s.gainMapJpeg != null) "主图已转 JPEG XL；Gain Map 按开关未嵌入（HDR 容器不再完整）" else "主图已转无损 JPEG XL，源图无 Gain Map"
                            report.appendLine(previewSummary)
                            if (s.gainMapJpeg != null) notes.add(PipelineNote("你关闭了 Gain Map 转 JPEG XL 选项：此 JPEG XL 预览模式下源图的 Gain Map 未被内嵌", true))
                        }
                    } else {
                        // Graceful fallback: no displayable JPEG preview found
                        ifd0Image = null
                        ifd0ExtraTags = baseIfd0Tags.filter { it.tag != 34675 && it.tag != 50879 }.toTypedArray()
                        previewExtraTags = emptyArray()
                        val why = if (s != null && !s.isDisplayablePrimary && s.primaryJpeg.isNotEmpty()) "内嵌预览为 LJPEG (SOF3) 或非基线可解码 JPEG，BitmapFactory 不可解" else "源文件没有可用的独立内嵌 JPEG 预览"
                        val msg = "$why，已优雅回退为「无内嵌预览」（RAW 置于 IFD0），未中断主 RAW 无损压缩"
                        previewSummary = msg
                        hdrSummary = "无内嵌预览（已回退）"
                        notes.add(PipelineNote(msg, true))
                        report.appendLine(msg)
                    }
                }

                PreviewMode.KEEP_ORIGINAL -> {
                    if (archivedImage != null) {
                        ifd0Image = archivedImage
                        previewSummary = "保留 JPEG XL 预览"
                        hdrSummary = if (gmPending != null) "保留 JPEG XL 预览及 HDR 增益图" else previewSummary
                        report.appendLine(hdrSummary)
                    } else if (selectedIfd0Jpeg != null) {
                        // Keep 100% original single-strip bytes (includes Ultra HDR Gain Map JPEG appended after primary EOI!)
                        val pv = selectedIfd0Jpeg!!
                        val origIfd0Off = TiffSubIfdInjector.readFirstIfdOffset(stagingFile)
                        val scalars = TiffSubIfdInjector.readIfdScalarLongs(stagingFile, origIfd0Off, setOf(262, 277, 258, 530))
                        val restoredSof = if (recoveredPreview) jpegSofInfo(pv.bytes) else null
                        val photo = when (restoredSof?.channels) {
                            1 -> 1
                            3 -> 6
                            else -> scalars[262]?.firstOrNull()?.toInt() ?: 6
                        }
                        val spp = scalars[277]?.firstOrNull()?.toInt()?.coerceIn(1, 4) ?: 3
                        val bps = scalars[258]?.firstOrNull()?.toInt() ?: 8
                        val pvSub = restoredSof?.subsampling?.toList() ?: scalars[530]
                        previewExtraTags = if (pvSub != null && pvSub.size >= 2) {
                            val bb = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                            bb.putShort(pvSub[0].toShort()); bb.putShort(pvSub[1].toShort())
                            arrayOf(RawJxl.Tag(530, 3, bb.array()))
                        } else emptyArray()

                        ifd0Image = RawJxl.ImageBlob(
                            width = pv.width, height = pv.height, bitsPerSample = bps, compression = 7,
                            samplesPerPixel = spp, photometric = photo, newSubFileType = 1, data = pv.bytes,
                        )
                        ifd0ExtraTags = baseIfd0Tags
                        previewSummary = if (recoveredPreview) "已从 JPEG XL 还原相册 JPEG 预览" else "IFD0 原内嵌 JPEG strip 原样保留 (${fmtBytes(pv.bytes.size.toLong())})，Photometric=$photo, SPP=$spp"
                        hdrSummary = if (recoveredPreview) {
                            if (s?.gainMapJpeg != null) "已还原 JPEG 预览及 HDR 增益图" else "已还原 JPEG 预览"
                        } else if (s?.gainMapJpeg != null) {
                            "HDR 容器 100% 字节不变：主 JPEG + Gain Map JPEG + MPF + XMP(Container:Directory/hdrgm) + ISO 21496-1 APP2 + ICC 完整保留在 IFD0 strip 内"
                        } else {
                            "原内嵌 JPEG 保持不变"
                        }
                        report.appendLine(previewSummary)
                        report.appendLine(hdrSummary)
                        // Also make a displayable preview thumb from primary JPEG for in-app browsing
                        val pThumbBytes = pBytesOrNull(s, pv.bytes)
                        val thumbOrient = resolvePreviewOrientation(baseIfd0Tags, pThumbBytes)
                        val tb = decodeSampled(pThumbBytes, 2)
                        if (tb != null) {
                            thumbOutPath = savePreviewThumb(tb, context, task.id, thumbOrient) ?: thumbOutPath
                            tb.recycle()
                        }
                    } else {
                        ifd0Image = null
                        ifd0ExtraTags = baseIfd0Tags
                        previewExtraTags = emptyArray()
                        val msg = "源文件无独立内嵌 JPEG 预览，「保持不变」无预览可保留，已自动将 RAW 置于 IFD0"
                        notes.add(PipelineNote(msg, true))
                        previewSummary = msg
                        hdrSummary = "无内嵌预览"
                        report.appendLine(msg)
                    }
                }

                PreviewMode.REMOVE -> {
                    ifd0Image = null
                    // RAW promoted to IFD0: IFD0 tags (Make/Model/ColorMatrix1/UniqueCameraModel etc.) still needed on IFD0 by DNG readers
                    ifd0ExtraTags = baseIfd0Tags.filter { it.tag != 34675 }.toTypedArray()
                    previewExtraTags = emptyArray()
                    previewSummary = "去除全部内嵌预览（RAW 位于 IFD0，NewSubFileType=0）"
                    hdrSummary = if (s?.gainMapJpeg != null) "已随内嵌 JPEG 预览一并去除 Gain Map（已在设置说明中告知）" else "无内嵌预览"
                    notes.add(PipelineNote("「去除预览」模式会连同内嵌 JPEG 中的 Gain Map 一并去除", s?.gainMapJpeg != null))
                    report.appendLine(previewSummary)
                }
            }

            ensureNotCancelled(isCancelled)
            // Map UI's two-level effort chips to v7-fast best tiers:
            // UI "Effort 1 · 极速" -> internal effort=2 (WP + 300 leaves, near-e10 ratio at ~0.5s/12MP),
            // UI "Effort 2 · 更小" -> internal effort=4 (max effort, WP + 450 leaves, smallest self-developed ratio).
            val rawJxlEffort = if (task.config.effort <= 1) 2 else 4
            val effortLabel = if (task.config.effort <= 1) "快速档位" else "优先减小体积"
            reporter.onProgress(if (ljpeg) "保存原始像素" else "无损压缩 RAW", 54, 0f, if (ljpeg) "DNG" else effortLabel)

            val baseName = task.input.displayName.substringBeforeLast('.', task.input.displayName).ifBlank { "RAW" }
            val outputTag = mode?.fileTag ?: if (preserveFp16) previewMode.fileTag else task.config.modeTag()
            val desiredOutputName = "${baseName}_${outputTag}.dng"
            val tempOutFile = File(context.cacheDir, "out_${task.id}.dng")
            if (tempOutFile.exists()) tempOutFile.delete()
            var outFile = tempOutFile

            val writeStart = System.currentTimeMillis()
            val rawInIfd0 = ifd0Image == null
            val rif = if (!ljpeg && task.config.useRifCif2) 2 else 1
            val cif = rif

            val opts = RawJxl.WriteOptions(
                width = width,
                height = height,
                // 2048x2048 JPEG XL tiles: 12 tiles on 50MP -> full 8-core write parallelism (~2.6s on X9U)
                // without per-tiny-tile MA-tree serial overhead of 1024/688 tiles; verified by Adobe dng_validate.
                tileWidth = 2048,
                tileLength = 2048,
                rowInterleave = rif,
                colInterleave = cif,
                bitsPerSampleTag = bpsTag,
                photometric = if (photometricRaw > 0) photometricRaw else 32803,
                rawInIfd0 = rawInIfd0,
                effort = rawJxlEffort,
                maxLeaves = 0,
                groupShift = 2,
                edgeMode = 0,
                numThreads = 0,
                digestPolicy = 0,
                includeJxlMetaTags = true,
                ifd0Image = ifd0Image,
                extraPreview = null,
                ifd0ExtraTags = ifd0ExtraTags,
                rawExtraTags = rawTags,
                previewExtraTags = previewExtraTags,
                exifIfdTags = exifTags,
                includeExifSubifd = true,
                privateData = effectivePrivate,
                privateOwner = null,
            )

            // Release preview byte arrays early to keep Java heap low during 100MB Bayer -> JPEG XL encoding
            previewExtraTags = emptyArray()

            outFileToCleanup = outFile
            if (ljpeg) {
                ParcelFileDescriptor.open(outFile, ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_READ_WRITE).use {
                    check((restoreDone || mode == RestoreMode.PREVIEW) && !outputIsFp16)
                    RawJxl.writeLjpegFd(opts, workingPixels, width, it.fd)
                }
            } else if (outputIsFp16) {
                RawJxl.writeDngFp16Path(opts, workingPixels, width, outFile.absolutePath)
            } else {
                RawJxl.writeDngPath(opts, workingPixels, width, outFile.absolutePath)
            }
            workingPixels = ShortArray(0) // release 100 MB ShortArray reference before post-checks
            System.gc()

            val writeSec = (System.currentTimeMillis() - writeStart) / 1000.0
            if (ljpeg) {
                report.appendLine("Bayer 已写为 256×256 无损 JPEG-92 分块，耗时 ${String.format(Locale.US, "%.2f", writeSec)} s")
            } else if (outputIsFp16) {
                report.appendLine("核心 FP16 无损 JPEG XL DNG 封装完成: ${fmtBytes(outFile.length())}，耗时 ${String.format(Locale.US, "%.2f", writeSec)} s；SampleFormat=3 (IEEE FP16), WhiteLevel=1, v7-fast FP16 内部 effort=$rawJxlEffort, groupShift=2, RIF=$rif, CIF=$cif, JXLDistance=0, NewRawImageDigest 已写入")
            } else {
                report.appendLine("核心 JPEG XL DNG 封装完成: ${fmtBytes(outFile.length())}，耗时 ${String.format(Locale.US, "%.2f", writeSec)} s；v7-fast 内部 effort=$rawJxlEffort, groupShift=2, RIF=$rif, CIF=$cif, JXLDistance=0, NewRawImageDigest 已写入")
            }
            reporter.onProgress("校验输出文件", 88, 50f, "")

            // Step 4: Append GainMap JPEG XL SubIFD if needed & verify container
            var injectedInfo = ""
            if (gmPending != null) {
                val res = TiffSubIfdInjector.appendGainMapSubIfd(
                    outFile, gmPending!!.jxlBytes, gmPending!!.width, gmPending!!.height, gmPending!!.spp,
                    gmPending!!.isoPayload, gmPending!!.gmXmp, gmPending!!.gmIcc,
                )
                // Verify GainMap IFD tags & 52557 byte-exactness directly from written file
                val gmEntries = TiffSubIfdInjector.readEntriesOfIfd(outFile, res.gainMapIfdOffset)
                val photoInFile = TiffSubIfdInjector.readIfdScalarLongs(outFile, res.gainMapIfdOffset, setOf(262, 254, 259, 277))
                val tag262 = photoInFile[262]?.firstOrNull()
                val tag52557 = gmEntries[52557]?.second
                val isoExact = (gmPending!!.isoPayload == null && tag52557 == null) || (tag52557 != null && gmPending!!.isoPayload!!.contentEquals(tag52557))
                val subOffsets = TiffSubIfdInjector.readSubIfdOffsets(outFile)
                check(res.gainMapIfdOffset in subOffsets) { "GainMap IFD offset missing from SubIFDs array" }
                check(tag262 == 52553L) { "GainMap IFD Photometric mismatch: $tag262" }
                check(isoExact) { "52557 metadata byte comparison failed" }

                injectedInfo = "后处理校验通过: SubIFDs 共 ${res.totalSubIfds} 个（新增 GainMap IFD @${res.gainMapIfdOffset}，Tile @${res.tileOffset}），52557 字节一致性=$isoExact"
                report.appendLine(injectedInfo)
            }

            // Verify RAW compression via inspectFd
            run {
                val outInfo = RawJxl.inspectPath(outFile.absolutePath)
                check(outInfo.sampleFormat == (if (outputIsFp16) 3 else 1)) {
                    "输出 RAW 的采样格式与像素类型不一致，已停止写入。"
                }
                check(outInfo.width == width && outInfo.height == height)
                check(outInfo.compression == (if (ljpeg) 7 else 52546)) { "RAW 压缩格式校验失败" }
                if (!ljpeg) check(outInfo.hasNewRawDigest) { "输出缺少 NewRawImageDigest" }
                if (mode != null) {
                    check(outInfo.hasPrivateData == (effectivePrivate != null)) { "还原数据校验失败" }
                    report.appendLine("输出格式 " + (if (outputIsFp16) "FP16" else "uint16") +
                        if (ljpeg) " LJPEG 无损 DNG" else " 无损 JPEG XL")
                }
                report.appendLine("输出 DNG inspectFd: ${outInfo.width}×${outInfo.height}, Compression=${outInfo.compression}, rawInIFD0=${outInfo.rawIsIfd0}, hasNewRawDigest=${outInfo.hasNewRawDigest}, DNGPrivateData=${outInfo.hasPrivateData}")
                ensureNotCancelled(isCancelled)
            }

            outputBytes = outFile.length()

            // Publish verified DNG into shared DCIM/Camera via MediaStore so it appears in system Gallery
            // and is accounted as user photos rather than app-private data.
            reporter.onProgress("保存 DNG 文件", 95, 50f, "DCIM/Camera")
            val published = try {
                OutputStorage.publishDngToDcimCamera(context, outFile, desiredOutputName)
            } catch (e: Exception) {
                notes.add(PipelineNote("写入 DCIM/Camera 失败（${e.message}），已回退保存至应用目录", true))
                null
            }
            if (published != null) {
                publishedToGallery = true
                outputPath = published.outputPath
                outputUri = published.outputUri
                report.appendLine("已保存至相册: ${published.locationLabel} (${published.outputPath})")
            } else {
                val fallbackDir = repo.outputDirectory()
                var fallbackFile = File(fallbackDir, desiredOutputName)
                var suffix = 1
                while (fallbackFile.exists()) {
                    fallbackFile = File(fallbackDir, "${baseName}_${outputTag}_$suffix.dng")
                    suffix++
                }
                if (!outFile.renameTo(fallbackFile)) {
                    outFile.copyTo(fallbackFile, overwrite = true)
                    outFile.delete()
                }
                outFile = fallbackFile
                outFileToCleanup = fallbackFile
                outputPath = fallbackFile.absolutePath
                outputUri = null
                report.appendLine("已保存至应用目录: ${fallbackFile.absolutePath}")
            }

            val totalSec = (System.currentTimeMillis() - t0) / 1000.0
            val savedPct = if (inFileSize > 0) (1.0 - outputBytes.toDouble() / inFileSize.toDouble()) * 100.0 else 0.0
            val summaryLine = "完成: ${fmtBytes(inFileSize.toLong())} → ${fmtBytes(outputBytes.toLong())} (${String.format(Locale.US, "%+.1f", -savedPct)}% 体积变化)，总耗时 ${String.format(Locale.US, "%.1f", totalSec)} s"
            report.appendLine(summaryLine)
            for (n in notes) report.appendLine((if (n.isWarning) "⚠ " else "• ") + n.text)

            succeeded = true
            return task.copy(
                status = TaskItem.Status.DONE,
                phase = "已完成",
                overallPercent = 100,
                phasePercent = 1f,
                speedText = "",
                outputPath = outputPath,
                outputUri = outputUri,
                outputBytes = outputBytes,
                originalBytes = inFileSize,
                restoreDone = restoreDone,
                restoreSha256 = restoreSha,
                previewModeUsed = when {
                    ifd0Image == null -> "无内嵌预览"
                    archivedImage != null -> "已保留 JPEG XL 预览"
                    recoveredPreview -> "已恢复 JPEG 预览"
                    else -> previewMode.label
                },
                hdrSummary = hdrSummary,
                detailReport = report.toString(),
                thumbCachePath = thumbOutPath,
                finishedAt = System.currentTimeMillis(),
            )
        } finally {
            if (!succeeded || publishedToGallery) {
                try { outFileToCleanup?.delete() } catch (_: Exception) { }
            }
            try { stagingFile.delete() } catch (_: Exception) { }
        }
    }

    private fun preservedGainMap(file: File, extras: List<RawJxl.OwnedPreview>): GainMapPending? {
        if (extras.isEmpty()) return null
        val blob = extras.singleOrNull()?.takeIf { it.sourceKind == 1 && it.compression == 52546 }
            ?: throw RawJxlException(-7, "无法原样保留这组预览，原文件未改动。")
        val injector = TiffSubIfdInjector
        val off = injector.readSubIfdOffsets(file).singleOrNull { offset ->
            val values = injector.readIfdScalarLongs(file, offset, setOf(262, 254))
            values[262]?.firstOrNull() == 52553L && values[254]?.firstOrNull() == 33L
        } ?: throw RawJxlException(-7, "未找到匹配的 HDR 增益图。")
        val tags = injector.readEntriesOfIfd(file, off)
        val spp = injector.readIfdScalarLongs(file, off, setOf(277))[277]?.firstOrNull()?.toInt() ?: 1
        return GainMapPending(blob.bytes, blob.width, blob.height, spp, tags[52557]?.second,
            tags[700]?.second, tags[34675]?.second, "保留原有 JPEG XL 增益图")
    }

    /** Inverse of tryJpegTranscodePreview. Never silently drop an archived gain map. */
    private fun restorePreview(
        base: RawJxl.OwnedPreview,
        previews: Array<RawJxl.OwnedPreview>,
    ): RawJxl.OwnedPreview {
        val jpeg = RawJxlJt.restoreJpegFromJxl(base.bytes, 4)
            ?: throw RawJxlException(-7, "这张预览没有保留原 JPEG 的重建数据，无法无损还原。")
        val scan = UltraHdrJpeg.parseJpeg(jpeg)
        if (!scan.complete || !scan.isDisplayableJpeg ||
            scan.sofWidth != base.width || scan.sofHeight != base.height) {
            throw RawJxlException(-7, "还原的 JPEG 预览校验失败。")
        }
        val extras = previews.filter { it !== base }
        val gmStart = UltraHdrJpeg.declaredGainMapOffset(jpeg, scan)
        val strip = if (extras.isEmpty()) {
            if (gmStart != null) throw RawJxlException(-7, "归档时未保留 HDR 增益图，无法完整还原预览。")
            jpeg
        } else {
            val gm = extras.singleOrNull { it.sourceKind == 1 && it.compression == 52546 }
            if (gm == null || extras.size != 1) throw RawJxlException(-7, "不支持此多预览布局，原文件已保留。")
            val gain = RawJxlJt.restoreJpegFromJxl(gm.bytes, 2)
                ?: throw RawJxlException(-7, "HDR 增益图缺少 JPEG 重建数据，无法无损还原。")
            val offset = gmStart ?: jpeg.size
            if (offset !in jpeg.size..(jpeg.size + 65536)) throw RawJxlException(-7, "HDR 预览偏移无效。")
            val joined = jpeg.copyOf(offset + gain.size)
            gain.copyInto(joined, offset)
            val restored = UltraHdrJpeg.splitStrip(joined)
            if (restored.gainMapJpeg?.contentEquals(gain) != true) {
                throw RawJxlException(-7, "HDR 增益图校验失败，已停止写入。")
            }
            joined
        }
        return RawJxl.OwnedPreview(base.width, base.height, 7, 0, true, strip)
    }

    private fun ensureNotCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CancellationException("用户取消任务")
    }

    private fun rawTagsList(tb: RawJxl.TagBundle?): Array<RawJxl.Tag> = tb?.raw ?: emptyArray()

    private fun findTag(arr: Array<RawJxl.Tag>, tag: Int): RawJxl.Tag? = arr.firstOrNull { it.tag == tag }

    private fun findTagRawThenIfd0(tb: RawJxl.TagBundle?, tag: Int): RawJxl.Tag? {
        if (tb == null) return null
        return findTag(tb.raw, tag) ?: findTag(tb.ifd0, tag)
    }

    private fun tagAscii(t: RawJxl.Tag?): String? {
        if (t == null || t.data.isEmpty()) return null
        var end = t.data.indexOf(0).let { if (it < 0) t.data.size else it }
        while (end > 0 && t.data[end - 1] <= 32.toByte()) end--
        return String(t.data, 0, end, Charsets.US_ASCII).trim().ifBlank { null }
    }

    private fun tagFirstInt(t: RawJxl.Tag?): Int? {
        if (t == null || t.data.isEmpty()) return null
        val bb = java.nio.ByteBuffer.wrap(t.data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        return when (t.type) {
            1, 7 -> bb.get(0).toInt() and 0xFF
            3 -> bb.getShort(0).toInt() and 0xFFFF
            4, 13 -> bb.getInt(0)
            else -> null
        }
    }

    /** Mirrors C++ oppo_read_focal_mm (Exif FocalLength tag 37386, RATIONAL num/den). */
    private fun tagFocalMm(tb: RawJxl.TagBundle?): Double {
        val t = (tb?.exif?.let { findTag(it, 37386) }) ?: findTagRawThenIfd0(tb, 37386) ?: return 0.0
        if (t.data.size < 8) return 0.0
        val bb = java.nio.ByteBuffer.wrap(t.data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val num = bb.getInt(0).toLong() and 0xFFFFFFFFL
        val den = bb.getInt(4).toLong() and 0xFFFFFFFFL
        return if (den != 0L) num.toDouble() / den.toDouble() else 0.0
    }

    /** Mirrors C++ oppo_read_black_level_zero exactly (returns false when tag 50714 is absent). */
    private fun tagBlackLevelZero(tb: RawJxl.TagBundle?): Boolean {
        if (tb == null) return false
        for (deltaTag in intArrayOf(50712, 50715, 50716)) {
            if (findTagRawThenIfd0(tb, deltaTag) != null) return false
        }
        val t = findTagRawThenIfd0(tb, 50714) ?: return false
        if (t.type != 3 && t.type != 4 && t.type != 5) return false
        if (t.countOrZero() != 1 && t.countOrZero() != 4) return false
        val count = t.countOrZero()
        val elemSz = when (t.type) { 3 -> 2; 4 -> 4; else -> 8 }
        if (t.data.size < elemSz * count) return false
        val bb = java.nio.ByteBuffer.wrap(t.data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        if (t.type == 5) {
            for (k in 0 until count) {
                val num = bb.getInt(k * 8).toLong() and 0xFFFFFFFFL
                val den = bb.getInt(k * 8 + 4).toLong() and 0xFFFFFFFFL
                if (num != 0L || den == 0L) return false
            }
            return true
        }
        for (i in 0 until elemSz * count) if (t.data[i].toInt() != 0) return false
        return true
    }

    private fun RawJxl.Tag.countOrZero(): Int {
        if (this.type <= 0) return 0
        val tsz = when (this.type) {
            3 -> 2
            4, 13 -> 4
            5, 10 -> 8
            else -> 1
        }
        return this.data.size / tsz
    }

    /** Mirrors C++ oppo_read_cfa_id_from_tiff (CFAPattern tag 33422). */
    private fun tagCfaId(tb: RawJxl.TagBundle?): Int {
        val t = findTagRawThenIfd0(tb, 33422) ?: return -1
        if (t.data.size < 4) return -1
        val p = intArrayOf(t.data[0].toInt() and 0xFF, t.data[1].toInt() and 0xFF, t.data[2].toInt() and 0xFF, t.data[3].toInt() and 0xFF)
        if (p.any { it > 2 }) return -1
        val pats = arrayOf(intArrayOf(0, 1, 1, 2), intArrayOf(1, 0, 2, 1), intArrayOf(1, 2, 0, 1), intArrayOf(2, 1, 1, 0))
        for (k in pats.indices) if (p.contentEquals(pats[k])) return k
        return -1
    }

    private fun buildDenoiseOptionsFromTags(tb: RawJxl.TagBundle?): RawJxl.DenoiseOptions {
        val wl = tagFirstInt(findTagRawThenIfd0(tb, 50717)) ?: 0
        val cfaId = tagCfaId(tb)
        return RawJxl.DenoiseOptions(
            make = tagAscii(findTagRawThenIfd0(tb, 271)),
            model = tagAscii(findTagRawThenIfd0(tb, 272)),
            uniqueCameraModel = tagAscii(findTagRawThenIfd0(tb, 50708)),
            forceGen = null,
            focalMm = tagFocalMm(tb),
            whiteLevel = wl,
            zeroBlackLevel = tagBlackLevelZero(tb),
            cfaId = cfaId,
            cfaPattern = null,
            forceBranch = 0,
            disableHwSin = false,
            numThreads = 0,
            skipSelfVerify = false,
        )
    }

    private fun pBytesOrNull(s: UltraHdrJpeg.UltraHdrSplit?, fallback: ByteArray): ByteArray = s?.primaryJpeg ?: fallback

    private fun UltraHdrJpeg.UltraHdrSplit.lengthBytes(): Int =
        (if (gainMapJpeg != null) primaryJpeg.size + gainMapJpeg.size else primaryJpeg.size)

    // ---------------- JPEG Lossless Transcoding (JPEG Recompression) helpers ----------------

    private class JpegSofInfo(val width: Int, val height: Int, val channels: Int, val precision: Int, val sofMarker: Int, val subsampling: LongArray?)

    private data class JtPreviewOutcome(
        val ifd0Image: RawJxl.ImageBlob,
        val ifd0Tags: Array<RawJxl.Tag>,
        val gmPending: GainMapPending?,
        val previewSummary: String,
        val hdrSummary: String,
        val thumbPath: String?,
        val notes: List<PipelineNote>,
    )

    /** Parses JPEG SOF header (unrotated codestream width/height, channel count, sample precision). */
    private fun jpegSofInfo(jpeg: ByteArray): JpegSofInfo? {
        if (jpeg.size < 20 || (jpeg[0].toInt() and 0xFF) != 0xFF || (jpeg[1].toInt() and 0xFF) != 0xD8) return null
        var pos = 2
        while (pos + 4 <= jpeg.size) {
            if ((jpeg[pos].toInt() and 0xFF) != 0xFF) { pos++; continue }
            while (pos < jpeg.size && (jpeg[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= jpeg.size) return null
            val marker = jpeg[pos].toInt() and 0xFF
            pos++
            if (marker == 0x00) continue
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) continue
            if (marker == 0xD9 || marker == 0xDA) return null
            if (pos + 2 > jpeg.size) return null
            val segLen = ((jpeg[pos].toInt() and 0xFF) shl 8) or (jpeg[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > jpeg.size) return null
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                if (segLen < 8) return null
                val precision = jpeg[pos + 2].toInt() and 0xFF
                val h = ((jpeg[pos + 3].toInt() and 0xFF) shl 8) or (jpeg[pos + 4].toInt() and 0xFF)
                val w = ((jpeg[pos + 5].toInt() and 0xFF) shl 8) or (jpeg[pos + 6].toInt() and 0xFF)
                val ch = jpeg[pos + 7].toInt() and 0xFF
                val sampling = if (ch == 3 && segLen >= 17) {
                    val y = jpeg[pos + 9].toInt() and 255
                    val uv = jpeg[pos + 12].toInt() and 255
                    longArrayOf(((y shr 4) / (uv shr 4).coerceAtLeast(1)).toLong(),
                        ((y and 15) / (uv and 15).coerceAtLeast(1)).toLong())
                } else null
                if (w > 0 && h > 0) return JpegSofInfo(w, h, ch, precision, marker, sampling)
                return null
            }
            pos += segLen
        }
        return null
    }

    /** Extracts ICC profile from JPEG APP2 ICC_PROFILE chunks (supports multi-chunk reassembly). */
    private fun extractJpegIccProfile(jpeg: ByteArray): ByteArray? {
        if (jpeg.size < 20) return null
        val sig = byteArrayOf(0x49, 0x43, 0x43, 0x5F, 0x50, 0x52, 0x4F, 0x46, 0x49, 0x4C, 0x45, 0x00) // "ICC_PROFILE\0"
        var pos = 2
        val chunks = hashMapOf<Int, ByteArray>()
        var expectedTotal = -1
        while (pos + 4 <= jpeg.size) {
            if ((jpeg[pos].toInt() and 0xFF) != 0xFF) { pos++; continue }
            while (pos < jpeg.size && (jpeg[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= jpeg.size) break
            val marker = jpeg[pos].toInt() and 0xFF
            pos++
            if (marker == 0x00) continue
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) continue
            if (marker == 0xDA || marker == 0xD9) break
            if (pos + 2 > jpeg.size) break
            val segLen = ((jpeg[pos].toInt() and 0xFF) shl 8) or (jpeg[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > jpeg.size) break
            if (marker == 0xE2 && segLen >= 16) {
                val p = pos + 2
                var match = true
                for (k in sig.indices) {
                    if (jpeg[p + k] != sig[k]) { match = false; break }
                }
                if (match) {
                    val seq = jpeg[p + 12].toInt() and 0xFF
                    val total = jpeg[p + 13].toInt() and 0xFF
                    if (seq in 1..255 && total >= 1 && seq <= total) {
                        if (expectedTotal < 0) expectedTotal = total
                        val dataLen = segLen - 16
                        val part = ByteArray(dataLen)
                        System.arraycopy(jpeg, p + 14, part, 0, dataLen)
                        chunks[seq] = part
                    }
                }
            }
            pos += segLen
        }
        if (chunks.isEmpty()) return null
        val total = expectedTotal.coerceAtLeast(chunks.keys.maxOrNull() ?: 1)
        if (chunks.size < total) return null
        val out = java.io.ByteArrayOutputStream()
        for (i in 1..total) {
            val c = chunks[i] ?: return null
            out.write(c, 0, c.size)
        }
        return out.toByteArray()
    }

    /**
     * JPEG Lossless Transcoding path for PreviewMode.JXL_LOSSLESS:
     * Encodes primary JPEG and (optionally) Gain Map JPEG concurrently on native threads directly from
     * quantized DCT coefficients (VarDCT -d 0 + jbrd), preserving Display P3 ICC, EXIF, quantization tables,
     * and allowing byte-identical recovery of the original JPEG files. No 50 MP Bitmap decode, no sRGB conversion,
     * and no preview pixel bloat. Returns null if Base JPEG is unsupported so caller falls back to pixel JPEG XL.
     */
    private fun tryJpegTranscodePreview(
        s: UltraHdrJpeg.UltraHdrSplit,
        baseIfd0Tags: Array<RawJxl.Tag>,
        encodeGainMap: Boolean,
        context: Context,
        taskId: String,
        reporter: ProgressReporter,
    ): JtPreviewOutcome? {
        val pBytes = s.primaryJpeg
        val pSof = jpegSofInfo(pBytes) ?: return null
        if (pSof.precision != 8 || (pSof.channels != 1 && pSof.channels != 3)) return null
        if (!RawJxlJt.isJpegTranscodable(pBytes)) return null

        val gmBytes = if (encodeGainMap) s.gainMapJpeg else null
        val gmSof = gmBytes?.let { jpegSofInfo(it) }
        val gmJtOk = gmBytes != null && gmSof != null && gmSof.precision == 8 &&
            (gmSof.channels == 1 || gmSof.channels == 3) && RawJxlJt.isJpegTranscodable(gmBytes)

        reporter.onProgress("压缩预览图", 30, 0f, if (gmJtOk) "含 HDR 增益图" else "")
        val tJt = System.currentTimeMillis()
        val pair = RawJxlJt.encodeJpegPairTranscode(pBytes, if (gmJtOk) gmBytes else null, 3) ?: return null
        val jtSec = (System.currentTimeMillis() - tJt) / 1000.0
        val pJxl = pair.getOrNull(0) ?: return null
        if (pJxl.size < 12) return null

        val pw = pSof.width
        val ph = pSof.height
        val pChannels = pSof.channels
        val ifd0Image = RawJxl.ImageBlob(
            width = pw, height = ph, bitsPerSample = 8, compression = 52546,
            samplesPerPixel = pChannels, photometric = if (pChannels == 1) 1 else 2, newSubFileType = 1, data = pJxl,
        )

        // IFD0 tags: keep camera metadata & Orientation (274). Adobe dng_jxl.cpp decodes JPEG XL with
        // JxlDecoderSetKeepOrientation(1), so pixel raster is unrotated SOF w×h and TIFF Orientation applies once.
        val filtered = baseIfd0Tags.filter {
            it.tag != 530 && it.tag != 34675 && it.tag != 700 && it.tag != 50879 && it.tag != 52557
        }.toMutableList()
        if (filtered.none { it.tag == 274 }) {
            filtered.add(RawJxl.Tag(274, 3, byteArrayOf(1, 0)))
        }
        val pIcc = extractJpegIccProfile(pBytes)
        if (pIcc != null && pIcc.isNotEmpty()) {
            filtered.add(RawJxl.Tag(34675, 7, pIcc))
        }
        val cleanXmp: ByteArray? = s.primaryXmp?.let { UltraHdrJpeg.cleanPrimaryXmpForJxl(it) }
        if (cleanXmp != null && cleanXmp.isNotEmpty()) {
            filtered.add(RawJxl.Tag(700, 1, cleanXmp))
        }

        // Fast subsampled thumbnail for in-app result card (no full 50 MP Bitmap allocation).
        var thumbPath: String? = null
        val thumbOrient = resolvePreviewOrientation(baseIfd0Tags, pBytes)
        val tb = decodeSampled(pBytes, 2)
        if (tb != null) {
            try { thumbPath = savePreviewThumb(tb, context, taskId, thumbOrient) } finally { tb.recycle() }
        }

        val pSavedPct = (1.0 - pJxl.size.toDouble() / pBytes.size.toDouble()) * 100.0
        val pLine = "IFD0 主预览: JPEG 无损重压缩 (JPEG Lossless Transcoding: VarDCT 量化系数无损 + jbrd 原 JPEG 字节级可逆还原) ${pw}×${ph}" +
            "（原 ${fmtBytes(pBytes.size.toLong())} → ${fmtBytes(pJxl.size.toLong())}，缩小 ${String.format(Locale.US, "%.2f", pSavedPct)}%，" +
            "容器 JPEG XL 单 tile (Compression=52546, Photometric=${if (pChannels == 1) 1 else 2}, SPP=$pChannels)，" +
            (if (pIcc != null) "Display P3 ICC ${pIcc.size} B 已保留到 tag 34675 且嵌入 JPEG XL " else "") +
            "，与 GM 并发转码总耗时 ${String.format(Locale.US, "%.2f", jtSec)} s）"

        val notes = arrayListOf<PipelineNote>()
        notes.add(PipelineNote("预览与 Gain Map 采用 JPEG 无损重压缩（非像素重编码）：Djxl / JxlDecoder 可逐字节还原相机原始 JPEG（含原 P3 ICC/EXIF/量化表）；旧版只认 JPEG 预览的第三方相册可能不直接预览内嵌 JPEG XL", false))

        var gmPending: GainMapPending? = null
        var hdrSummary = ""
        val isoSummary = UltraHdrJpeg.parseIsoSummary(s.isoPayload)
        val isoDesc = if (s.isoPayload != null) {
            val hs = if (isoSummary?.alternateHdrHeadroom != null) String.format(Locale.US, " (alternate HDR headroom=%.5f, isMultichannel=${isoSummary.isMultiChannel})", isoSummary.alternateHdrHeadroom) else ""
            "${s.isoPayload.size} B 原样写入 tag 52557 (ttUndefined)$hs"
        } else {
            "未找到 >=21B 的完整 ISO 21496-1 GainMapMetadata 块，未写 tag 52557"
        }

        if (encodeGainMap && gmBytes != null) {
            val gmJxl = if (gmJtOk) pair.getOrNull(1) else null
            if (gmJxl != null && gmSof != null && gmJxl.size >= 12) {
                val gw = gmSof.width
                val gh = gmSof.height
                val gmSpp = gmSof.channels
                val gmSavedPct = (1.0 - gmJxl.size.toDouble() / gmBytes.size.toDouble()) * 100.0
                notes.add(PipelineNote(isoDesc, s.isoPayload == null))
                val gmLine = "HDR Gain Map: JPEG 无损重压缩 ${gw}×${gh} ${if (gmSpp == 1) "Gray8" else "RGB8"}（原 ${fmtBytes(gmBytes.size.toLong())} → ${fmtBytes(gmJxl.size.toLong())}，" +
                    "缩小 ${String.format(Locale.US, "%.2f", gmSavedPct)}%，并发执行额外耗时≈0；可字节级还原原 GM JPEG）→ piGainMap SubIFD " +
                    "(NewSubFileType=33, Photometric=52553, Compression=52546, 单 tile 容器)，$isoDesc" +
                    (if (s.gmXmp != null && s.gmXmp.isNotEmpty()) "，保留 GM XMP (${s.gmXmp.size} B)" else "") +
                    (if (s.gmIcc != null && s.gmIcc.isNotEmpty()) "，保留 GM ICC (${s.gmIcc.size} B)" else "")
                gmPending = GainMapPending(gmJxl, gw, gh, gmSpp, s.isoPayload, s.gmXmp, s.gmIcc, gmLine)
                hdrSummary = gmLine
            } else {
                // GM JPEG variant not JT-compatible: keep Base JT and encode GM via legacy pixel JPEG XL fallback.
                val fb = try {
                    encodeGmPixelFallback(s, gmBytes, reporter, notes, isoDesc)
                } catch (_: Throwable) { null }
                gmPending = fb
                hdrSummary = fb?.note ?: "Gain Map JPEG 无损转码与像素回退均不可用，主预览已按 JPEG 无损重压缩保存"
            }
        } else {
            hdrSummary = if (gmBytes != null) "主预览已转 JPEG XL（JPEG 无损重压缩）；Gain Map 按开关未嵌入" else "主预览已转无损 JPEG XL（JPEG 无损重压缩），源图无 Gain Map"
            notes.add(PipelineNote("预览为 JPEG 无损重压缩容器 JPEG XL（非原 JPEG strip 直存），与 KEEP_ORIGINAL 模式不同：需 JPEG XL 解码或还原为 JPEG 后查看", false))
        }

        return JtPreviewOutcome(ifd0Image, filtered.toTypedArray(), gmPending, pLine, hdrSummary, thumbPath, notes)
    }

    /** Pixel-space JPEG XL fallback for Gain Map JPEGs that cannot be JPEG-transcoded (e.g. unusual SOF variants). */
    private fun encodeGmPixelFallback(
        s: UltraHdrJpeg.UltraHdrSplit,
        gmBytes: ByteArray,
        reporter: ProgressReporter,
        notes: MutableList<PipelineNote>,
        isoDesc: String,
    ): GainMapPending? {
        reporter.onProgress("压缩 HDR 增益图", 42, 0f, "保留高动态范围")
        val srgbSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = srgbSpace
            inScaled = false
        }
        val gmDecoded = BitmapFactory.decodeByteArray(gmBytes, 0, gmBytes.size, opts) ?: return null
        val gmBmp = if (gmDecoded.config != Bitmap.Config.ARGB_8888) {
            val c = gmDecoded.copy(Bitmap.Config.ARGB_8888, false)
            gmDecoded.recycle()
            c
        } else gmDecoded
        val isoSummary = UltraHdrJpeg.parseIsoSummary(s.isoPayload)
        val gmSpp = when {
            isoSummary != null -> if (isoSummary.isMultiChannel) 3 else 1
            else -> 3
        }
        val gmJxl: ByteArray
        val bw = gmBmp.width
        val bh = gmBmp.height
        try {
            gmJxl = RawJxlExt.encodeBitmapJxl(gmBmp, gmSpp, 1, 1, 0, -1, 1, false)
        } finally {
            gmBmp.recycle()
        }
        val wFinal = s.gainMapWidth.takeIf { it > 0 } ?: bw
        val hFinal = s.gainMapHeight.takeIf { it > 0 } ?: bh
        val gmLine = "HDR Gain Map（GM JPEG 非标准 Huffman 变体，已回退像素无损 JPEG XL）: ${wFinal}×${hFinal} " +
            "${fmtBytes(gmBytes.size.toLong())} → ${fmtBytes(gmJxl.size.toLong())}，$isoDesc"
        notes.add(PipelineNote("Gain Map JPEG 非 JPEG Lossless Transcoding 支持的标准 8-bit Huffman 变体，该 Gain Map 已回退为像素级无损 JPEG XL 编码", true))
        return GainMapPending(gmJxl, wFinal, hFinal, gmSpp, s.isoPayload, s.gmXmp, s.gmIcc, gmLine)
    }

    private fun copyUriToFile(context: Context, uri: Uri, dst: File): Long {
        val cr = context.contentResolver
        var total = 0L
        try {
            cr.openInputStream(uri)?.use { ins ->
                FileOutputStream(dst).use { out ->
                    val buf = ByteArray(512 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                    out.fd.sync()
                }
            } ?: throw java.io.IOException("无法打开内容 URI（返回空流）: $uri")
        } catch (e: SecurityException) {
            throw RawJxlException(-4, "文件读取权限已失效，请重新选择该文件后再试。")
        }
        if (total <= 0L) throw java.io.IOException("源文件为空或无法读取: $uri")
        return total
    }

    private fun decodeSampled(bytes: ByteArray, sample: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) { null }
    }

    /** Maps EXIF/TIFF Orientation (1..8) to (clockwiseRotationDegrees, postFlipHorizontal). */
    internal fun exifOrientationTransform(orientation: Int): Pair<Float, Boolean> = when (orientation) {
        2 -> 0f to true
        3 -> 180f to false
        4 -> 180f to true
        5 -> 90f to true
        6 -> 90f to false
        7 -> 270f to true
        8 -> 270f to false
        else -> 0f to false
    }

    internal fun applyExifOrientation(bmp: Bitmap, orientation: Int): Bitmap {
        val (deg, flipX) = exifOrientationTransform(orientation)
        if (deg == 0f && !flipX) return bmp
        val m = android.graphics.Matrix().apply {
            if (deg != 0f) postRotate(deg)
            if (flipX) postScale(-1f, 1f)
        }
        return try {
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        } catch (_: Throwable) {
            bmp
        }
    }

    internal fun resolvePreviewOrientation(ifd0Tags: Array<RawJxl.Tag>?, jpegBytes: ByteArray?): Int {
        val tiffOrient = ifd0Tags?.firstOrNull { it.tag == 274 }?.let { tagFirstInt(it) } ?: 0
        if (tiffOrient in 2..8) return tiffOrient
        if (jpegBytes != null && jpegBytes.size >= 4) {
            val jpegOrient = runCatching {
                androidx.exifinterface.media.ExifInterface(java.io.ByteArrayInputStream(jpegBytes))
                    .getAttributeInt(
                        androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                        androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL,
                    )
            }.getOrDefault(1)
            if (jpegOrient in 2..8) return jpegOrient
        }
        return if (tiffOrient in 1..8) tiffOrient else 1
    }

    private fun savePreviewThumb(bmp: Bitmap, context: Context, id: String, orientation: Int = 1): String? {
        return try {
            // Downscale to max 1920 px for crisp yet lightweight in-app result preview
            val maxDim = maxOf(bmp.width, bmp.height)
            val scaled = if (maxDim > 1920) {
                val scale = 1920.0 / maxDim
                val sw = (bmp.width * scale).toInt().coerceAtLeast(1)
                val sh = (bmp.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bmp, sw, sh, true)
            } else bmp
            val upright = applyExifOrientation(scaled, orientation)
            if (scaled !== bmp && upright !== scaled) scaled.recycle()
            val f = File(context.filesDir, "thumbs/res_v2_$id.jpg")
            f.parentFile?.mkdirs()
            FileOutputStream(f).use { upright.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            if (upright !== bmp) upright.recycle()
            f.absolutePath
        } catch (_: Throwable) { null }
    }

    fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    fun fmtBytes(b: Long): String {
        return when {
            b >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024 * 1024))
            b >= 1024L * 1024 -> String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024))
            b >= 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            else -> "$b B"
        }
    }
}
