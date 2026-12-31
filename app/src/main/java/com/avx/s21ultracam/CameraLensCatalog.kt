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
    val isPhysicalOnly: Boolean,
    val isHiddenId: Boolean = false
) {
    fun shortBadge(): String = "ID $id • ${eq35Mm.toInt()}mm" + if (supportsRaw) " • RAW" else ""
}

class CameraLensCatalog(private val context: Context) {

    private val prefs = context.getSharedPreferences("s21_ultracam_prefs", Context.MODE_PRIVATE)
    val allLenses = mutableListOf<CameraLensInfo>()
    val slotMap = mutableMapOf<LensSlot, CameraLensInfo>()
    val probeLog = mutableListOf<String>()

    // Verified Galaxy S21 Ultra Snapdragon (SM-G998U1) rear camera IDs
    private val preferredIds = mapOf(
        LensSlot.MAIN to "0",
        LensSlot.UW to "2",
        LensSlot.TELE_3X to "52",
        LensSlot.TELE_10X to "54"
    )

    // Samsung virtual/logical IDs that often fail SESSION_REGULAR with Broken pipe (-32)
    private val autoSkipIds = setOf("20", "21", "22", "23", "50", "56", "58")

    fun discover() {
        allLenses.clear()
        slotMap.clear()
        probeLog.clear()

        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val seenIds = mutableSetOf<String>()

        // 1. Standard cameraIdList
        for (id in manager.cameraIdList) {
            if (seenIds.add(id)) {
                inspectCamera(manager, id, isPhysicalOnly = false, isHiddenId = false)?.let { allLenses.add(it) }
            }
            try {
                val chars = manager.getCameraCharacteristics(id)
                for (pid in chars.physicalCameraIds) {
                    if (seenIds.add(pid)) {
                        inspectCamera(manager, pid, isPhysicalOnly = true, isHiddenId = false)?.let { allLenses.add(it) }
                    }
                }
            } catch (_: Exception) {
            }
        }

        // 2. Actively probe hidden Samsung Camera2 IDs (52 = 3x, 54 = 10x)
        for (num in 4..100) {
            val id = num.toString()
            if (seenIds.contains(id)) continue
            val info = inspectCamera(
                manager,
                id,
                isPhysicalOnly = false,
                isHiddenId = true,
                logKeyIds = (id == "52" || id == "54")
            )
            if (info != null) {
                seenIds.add(id)
                allLenses.add(info)
            }
        }

        val rearAuto = allLenses.filter { !it.isFront && it.eq35Mm > 0f && it.id !in autoSkipIds }

        // 3. Assign: Manual override -> Verified S21U preferred ID -> eq35 heuristic
        for (slot in LensSlot.entries) {
            val overrideId = getOverride(slot)
            if (overrideId != null) {
                val existing = allLenses.firstOrNull { it.id == overrideId }
                if (existing != null) {
                    slotMap[slot] = existing
                    continue
                }
                val direct = inspectCamera(manager, overrideId, isPhysicalOnly = false, isHiddenId = true, logKeyIds = true)
                if (direct != null) {
                    allLenses.add(direct)
                    slotMap[slot] = direct
                    continue
                }
            }

            val prefId = preferredIds[slot]
            val prefLens = if (prefId != null) allLenses.firstOrNull { it.id == prefId } else null
            if (prefLens != null) {
                slotMap[slot] = prefLens
                continue
            }

            val candidates = rearAuto.filter { lens ->
                when (slot) {
                    LensSlot.UW -> lens.eq35Mm in 8f..19f
                    LensSlot.MAIN -> lens.eq35Mm in 20f..35f
                    LensSlot.TELE_3X -> lens.eq35Mm in 45f..120f
                    LensSlot.TELE_10X -> lens.eq35Mm >= 160f
                }
            }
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
        isPhysicalOnly: Boolean,
        isHiddenId: Boolean,
        logKeyIds: Boolean = false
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

            if (logKeyIds) {
                probeLog.add("ID $id OK (~${eq35.toInt()}mm)")
            }

            CameraLensInfo(
                id = id,
                isFront = isFront,
                focalMm = focal,
                eq35Mm = eq35,
                supportsRaw = hasRaw,
                hardwareLevel = hwLabel,
                sensorSizeLabel = sizeLabel,
                isPhysicalOnly = isPhysicalOnly,
                isHiddenId = isHiddenId
            )
        } catch (e: Exception) {
            if (logKeyIds) {
                probeLog.add("ID $id ERR: ${e.javaClass.simpleName}: ${e.message}")
            }
            null
        }
    }
}
