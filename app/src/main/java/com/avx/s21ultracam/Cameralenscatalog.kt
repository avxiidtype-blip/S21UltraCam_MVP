package com.avx.s21ultracam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import kotlin.math.abs
import kotlin.math.hypot

enum class LensSlot(val label: String, val targetEqMm: Float) {
    UW("0.6x", 13f),
    MAIN("1x", 24f),
    TELE_3X("3x", 70f),
    TELE_10X("10x", 240f)
}

data class CameraLensInfo(
    val id: String,
    val isFront: Boolean,
    val focalMm: Float,
    val eq35Mm: Float,
    val supportsRaw: Boolean,
    val hardwareLevel: String,
    val sensorSizeLabel: String,
    val isPhysicalOnly: Boolean
) {
    fun shortBadge(): String = "ID $id • ${eq35Mm.toInt()}mm" + if (supportsRaw) " • RAW" else ""
}

class CameraLensCatalog(private val context: Context) {

    private val prefs = context.getSharedPreferences("s21_ultracam_prefs", Context.MODE_PRIVATE)
    val allLenses = mutableListOf<CameraLensInfo>()
    val slotMap = mutableMapOf<LensSlot, CameraLensInfo>()

    fun discover() {
        allLenses.clear()
        slotMap.clear()

        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val seenIds = mutableSetOf<String>()

        for (id in manager.cameraIdList) {
            if (seenIds.add(id)) {
                inspectCamera(manager, id, isPhysicalOnly = false)?.let { allLenses.add(it) }
            }
            // Also probe logical camera physical sub-IDs on One UI
            try {
                val chars = manager.getCameraCharacteristics(id)
                for (pid in chars.physicalCameraIds) {
                    if (seenIds.add(pid)) {
                        inspectCamera(manager, pid, isPhysicalOnly = true)?.let { allLenses.add(it) }
                    }
                }
            } catch (_: Exception) {
            }
        }

        val rear = allLenses.filter { !it.isFront && it.eq35Mm > 0f }

        // Auto-assign by 35mm-equivalent focal length
        for (slot in LensSlot.entries) {
            val overrideId = getOverride(slot)
            val forced = overrideId?.let { ov -> allLenses.firstOrNull { it.id == ov } }
            if (forced != null) {
                slotMap[slot] = forced
                continue
            }

            val candidates = rear.filter { lens ->
                when (slot) {
                    LensSlot.UW -> lens.eq35Mm in 8f..19f
                    LensSlot.MAIN -> lens.eq35Mm in 20f..35f
                    LensSlot.TELE_3X -> lens.eq35Mm in 45f..120f
                    LensSlot.TELE_10X -> lens.eq35Mm >= 160f
                }
            }
            // Prefer top-level IDs (directly openable) over physical-only sub-IDs
            val best = candidates
                .sortedWith(
                    compareBy<CameraLensInfo> { it.isPhysicalOnly }
                        .thenByDescending { it.supportsRaw }
                        .thenBy { abs(it.eq35Mm - slot.targetEqMm) }
                )
                .firstOrNull()

            if (best != null) {
                slotMap[slot] = best
            }
        }

        // Fallbacks for Galaxy S21 Ultra Snapdragon if eq35 heuristic misses an aux lens
        if (!slotMap.containsKey(LensSlot.MAIN)) {
            rear.firstOrNull { it.id == "0" }?.let { slotMap[LensSlot.MAIN] = it }
        }
        if (!slotMap.containsKey(LensSlot.UW)) {
            rear.firstOrNull { it.id == "2" }?.let { slotMap[LensSlot.UW] = it }
        }
        if (!slotMap.containsKey(LensSlot.TELE_3X)) {
            rear.firstOrNull { it.id == "52" }?.let { slotMap[LensSlot.TELE_3X] = it }
        }
    }

    fun getOverride(slot: LensSlot): String? {
        val v = prefs.getString("override_${slot.name}", null)?.trim()
        return if (v.isNullOrEmpty()) null else v
    }

    fun setOverride(slot: LensSlot, id: String?) {
        prefs.edit().putString("override_${slot.name}", id?.trim()).apply()
    }

    private fun inspectCamera(
        manager: CameraManager,
        id: String,
        isPhysicalOnly: Boolean
    ): CameraLensInfo? {
        return try {
            val chars = manager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            val isFront = facing == CameraCharacteristics.LENS_FACING_FRONT

            val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
            val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val eq35 = if (physSize != null && focal > 0f) {
                val diag = hypot(physSize.width.toDouble(), physSize.height.toDouble()).toFloat()
                if (diag > 0f) focal * 43.2666f / diag else 0f
            } else 0f

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val hasRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)

            val hwInt = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1
            val hwLabel = when (hwInt) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXT"
                else -> "LVL_$hwInt"
            }

            val sizeLabel = if (physSize != null) {
                String.format("%.2f×%.2fmm", physSize.width, physSize.height)
            } else "n/a"

            CameraLensInfo(
                id = id,
                isFront = isFront,
                focalMm = focal,
                eq35Mm = eq35,
                supportsRaw = hasRaw,
                hardwareLevel = hwLabel,
                sensorSizeLabel = sizeLabel,
                isPhysicalOnly = isPhysicalOnly
            )
        } catch (_: Exception) {
            null
        }
    }
}
