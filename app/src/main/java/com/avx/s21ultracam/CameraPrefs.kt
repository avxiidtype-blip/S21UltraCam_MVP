package com.avx.s21ultracam

import android.content.Context

enum class AppTheme(val label: String, val bg: Int, val card: Int, val text: Int, val sub: Int, val isDark: Boolean) {
    LIGHT("Светлая", 0xFFF5DCE6.toInt(), 0xEEFFFFFF.toInt(), 0xFF1B161A.toInt(), 0xFF6B5D65.toInt(), false),
    SEPIA("Сепия", 0xFFF2E6D8.toInt(), 0xEEFAF4EC.toInt(), 0xFF2B2118.toInt(), 0xFF7A6857.toInt(), false),
    TONAL("Тональный", 0xFFE9E2F5.toInt(), 0xEEF6F3FC.toInt(), 0xFF1C1728.toInt(), 0xFF665D7A.toInt(), false),
    DARK("Тёмная", 0xFF0D0D11.toInt(), 0xFF1C1C23.toInt(), 0xFFFFFFFF.toInt(), 0xFFA7A0AB.toInt(), true)
}

object AccentPalette {
    val colors = intArrayOf(
        0xFFE6328D.toInt(), // Magenta (Harmonia default)
        0xFF2F80ED.toInt(), // Royal Blue
        0xFF00BCD4.toInt(), // Cyan
        0xFF7C4DFF.toInt(), // Deep Violet
        0xFF1FA855.toInt(), // Emerald
        0xFFF5A623.toInt(), // Amber Gold
        0xFFFF6B4A.toInt(), // Coral Orange
        0xFFE53935.toInt(), // Crimson
        0xFF009688.toInt(), // Teal
        0xFFFF5E8E.toInt(), // Rose
        0xFF607D8B.toInt(), // Slate
        0xFF18181B.toInt()  // Mono Black
    )
}

class CameraPrefs(context: Context) {
    private val p = context.getSharedPreferences("avx_ultracam_v4", Context.MODE_PRIVATE)

    var themeIndex: Int
        get() = p.getInt("theme_idx", 0).coerceIn(0, AppTheme.entries.lastIndex)
        set(v) = p.edit().putInt("theme_idx", v).apply()

    var accentColor: Int
        get() = p.getInt("accent_color", AccentPalette.colors[0])
        set(v) = p.edit().putInt("accent_color", v).apply()

    var styleIndex: Int
        get() = p.getInt("style_idx", 0).coerceIn(0, IspMode.entries.lastIndex)
        set(v) = p.edit().putInt("style_idx", v).apply()

    var watermarkIndex: Int
        get() = p.getInt("wm_idx", 0).coerceIn(0, WatermarkStyle.entries.lastIndex)
        set(v) = p.edit().putInt("wm_idx", v).apply()

    var watermarkSignature: String
        get() = p.getString("wm_sig", "Shot on AvX") ?: "Shot on AvX"
        set(v) = p.edit().putString("wm_sig", v).apply()

    var warmth: Int
        get() = p.getInt("warmth", 50) // 0 cool .. 50 neutral .. 100 warm
        set(v) = p.edit().putInt("warmth", v).apply()

    var contrast: Int
        get() = p.getInt("contrast", 55) // 0..100
        set(v) = p.edit().putInt("contrast", v).apply()

    var saturation: Int
        get() = p.getInt("saturation", 50) // 0..100
        set(v) = p.edit().putInt("saturation", v).apply()

    var dehazeLevel: Int
        get() = p.getInt("dehaze_lvl", 55) // 0..100
        set(v) = p.edit().putInt("dehaze_lvl", v).apply()

    var denoiseLevel: Int
        get() = p.getInt("denoise_lvl", 55) // 0..100
        set(v) = p.edit().putInt("denoise_lvl", v).apply()

    var sharpenLevel: Int
        get() = p.getInt("sharpen_lvl", 35) // 0..100 (gentle default -> zero halo!)
        set(v) = p.edit().putInt("sharpen_lvl", v).apply()

    var vignetteLevel: Int
        get() = p.getInt("vignette_lvl", 30) // 0..100
        set(v) = p.edit().putInt("vignette_lvl", v).apply()

    var grainLevel: Int
        get() = p.getInt("grain_lvl", 20) // 0..100
        set(v) = p.edit().putInt("grain_lvl", v).apply()

    var burstFrames: Int
        get() = p.getInt("burst_frames", 4).coerceIn(1, 6)
        set(v) = p.edit().putInt("burst_frames", v).apply()

    var showGrid: Boolean
        get() = p.getBoolean("show_grid", false)
        set(v) = p.edit().putBoolean("show_grid", v).apply()

    var showHistogram: Boolean
        get() = p.getBoolean("show_hist", true)
        set(v) = p.edit().putBoolean("show_hist", v).apply()

    var adaptiveHdr: Boolean
        get() = p.getBoolean("adaptive_hdr", true)
        set(v) = p.edit().putBoolean("adaptive_hdr", v).apply()

    var dehazeOn: Boolean
        get() = p.getBoolean("dehaze_on", true)
        set(v) = p.edit().putBoolean("dehaze_on", v).apply()

    var smartDenoise: Boolean
        get() = p.getBoolean("smart_nr", true)
        set(v) = p.edit().putBoolean("smart_nr", v).apply()

    var saveRawToo: Boolean
        get() = p.getBoolean("save_raw_too", false)
        set(v) = p.edit().putBoolean("save_raw_too", v).apply()

    var rawOnlyMode: Boolean
        get() = p.getBoolean("raw_only", false)
        set(v) = p.edit().putBoolean("raw_only", v).apply()

    val theme: AppTheme get() = AppTheme.entries[themeIndex]
}
