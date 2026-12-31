package com.avx.s21ultracam

object NativeIsp {
    val loaded: Boolean = try {
        System.loadLibrary("ultracam_isp")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    external fun processMultiFrame(
        outPixels: IntArray,
        frameArrays: Array<IntArray>,
        w: Int,
        h: Int,
        styleOrdinal: Int,
        adaptiveHdr: Boolean,
        nightMode: Boolean,
        dehazeOn: Boolean,
        smartDenoise: Boolean,
        halationOn: Boolean,
        focusDiopters: Float,
        warmth: Int,
        contrastPct: Int,
        satPct: Int,
        dehazePct: Int,
        denoisePct: Int,
        sharpenPct: Int,
        vignettePct: Int,
        grainPct: Int,
        lensChromaNr: Float,
        lensLumaNr: Float,
        lensDehaze: Float,
        lensSharpen: Float
    )
}
