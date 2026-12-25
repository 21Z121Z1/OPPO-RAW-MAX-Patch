package io.rawjxl

import android.graphics.Bitmap

/**
 * Extension entry point for 8-bit RGB / single-channel lossless JXL encoding (embedded preview & HDR gain map).
 * Core RAW JXL APIs remain in [RawJxl] with unchanged ABI.
 */
object RawJxlExt {
    init {
        System.loadLibrary("rawjxl_jni")
    }

    /**
     * Encode [bitmap] into a bare lossless JXL codestream (FF 0A, JXLDistance = 0).
     * @param channels 3 for RGB8, 1 for Rec.601 luma Gray8 (identity on neutral R=G=B pixels)
     * @param effort phone path uses 1 (fast) or 2 (balanced); >=3 uses weighted predictor (slow, avoid on mobile)
     * @param groupShift 1 = 256px groups, 0 = 128px groups
     * @param maxLeaves 0 = auto by effort
     * @param forcedRct -1 = auto RCT selection, 0..41 explicit
     * @param colorspace 0 = auto (sRGB for 8-bit RGB), 1 = sRGB
     */
    @JvmStatic
    external fun encodeBitmapJxl(
        bitmap: Bitmap,
        channels: Int,
        effort: Int,
        groupShift: Int,
        maxLeaves: Int,
        forcedRct: Int,
        colorspace: Int,
        useSqueeze: Boolean = false,
    ): ByteArray
}
