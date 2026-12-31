package com.avx.s21ultracam

import java.nio.ByteBuffer

object NativeRawEngine {
    val loaded: Boolean = try {
        System.loadLibrary("ultracam_isp")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    external fun rawInit(
        srcW: Int, srcH: Int, scaleFactor: Float, cfaArrangement: Int,
        bl0: Float, bl1: Float, bl2: Float, bl3: Float, whiteLevel: Float,
        wbR: Float, wbG: Float, wbB: Float
    )

    external fun rawAddFrame(directBuffer: ByteBuffer, rowStrideBytes: Int): Int
    external fun rawGetOutWidth(): Int
    external fun rawGetOutHeight(): Int
    external fun rawApplyVelvetDenoise(strengthPct: Float)
    external fun rawRenderSrgb(outPixels: IntArray)
    external fun rawRenderSrgbScaled(outPixels: IntArray, dstW: Int, dstH: Int)
    external fun rawWriteLinearDng(filePath: String, exifOrientation: Int, cmNum: IntArray, cmDen: IntArray): Boolean
    external fun rawClear()
}
