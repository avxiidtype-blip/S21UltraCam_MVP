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
        0xFFE6328D.toInt(), 0xFF2F80ED.toInt(), 0xFF00BCD4.toInt(), 0xFF7C4DFF.toInt(),
        0xFF1FA855.toInt(), 0xFFF5A623.toInt(), 0xFFFF6B4A.toInt(), 0xFFE53935.toInt(),
        0xFF009688.toInt(), 0xFFFF5E8E.toInt(), 0xFF607D8B.toInt(), 0xFF18181B.toInt()
    )
}

class CameraPrefs(context: Context) {
    private val p = context.getSharedPreferences("avx_ultracam_v6", Context.MODE_PRIVATE)

    var themeIndex: Int
        get() = p.getInt("theme_idx", 0).coerceIn(0, AppTheme.entries.lastIndex)
        set(v) = p.edit().putInt("theme_idx", v).apply()
    var accentColor: Int
        get() = p.getInt("accent_color", AccentPalette.colors[0])
        set(v) = p.edit().putInt("accent_color", v).apply()
    // Default profile set to NAT (index 3 = Натур. / stock) via new key so existing installs switch cleanly
    var styleIndex: Int
        get() = p.getInt("style_idx_v2", 3).coerceIn(0, IspMode.entries.lastIndex)
        set(v) = p.edit().putInt("style_idx_v2", v).apply()
    var watermarkIndex: Int
        get() = p.getInt("wm_idx", 0).coerceIn(0, WatermarkStyle.entries.lastIndex)
        set(v) = p.edit().putInt("wm_idx", v).apply()
    var watermarkSignature: String
        get() = p.getString("wm_sig", "Shot on AvX") ?: "Shot on AvX"
        set(v) = p.edit().putString("wm_sig", v).apply()
    var warmth: Int
        get() = p.getInt("warmth", 50)
        set(v) = p.edit().putInt("warmth", v).apply()
    var contrast: Int
        get() = p.getInt("contrast", 50)
        set(v) = p.edit().putInt("contrast", v).apply()
    var saturation: Int
        get() = p.getInt("saturation", 50)
        set(v) = p.edit().putInt("saturation", v).apply()
    var dehazeLevel: Int
        get() = p.getInt("dehaze_lvl", 55)
        set(v) = p.edit().putInt("dehaze_lvl", v).apply()
    var denoiseLevel: Int
        get() = p.getInt("denoise_lvl", 55)
        set(v) = p.edit().putInt("denoise_lvl", v).apply()
    var sharpenLevel: Int
        get() = p.getInt("sharpen_lvl", 35)
        set(v) = p.edit().putInt("sharpen_lvl", v).apply()
    var vignetteLevel: Int
        get() = p.getInt("vignette_lvl", 28)
        set(v) = p.edit().putInt("vignette_lvl", v).apply()
    var grainLevel: Int
        get() = p.getInt("grain_lvl", 18)
        set(v) = p.edit().putInt("grain_lvl", v).apply()
    var burstFrames: Int
        get() = p.getInt("burst_frames", 3).coerceIn(1, 5)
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
    var halationOn: Boolean
        get() = p.getBoolean("halation_on", true)
        set(v) = p.edit().putBoolean("halation_on", v).apply()
    var saveRawToo: Boolean
        get() = p.getBoolean("save_raw_too", false)
        set(v) = p.edit().putBoolean("save_raw_too", v).apply()
    var rawOnlyMode: Boolean
        get() = p.getBoolean("raw_only", false)
        set(v) = p.edit().putBoolean("raw_only", v).apply()

    var indigoRawEnabled: Boolean
        get() = p.getBoolean("indigo_raw_on", true)
        set(v) = p.edit().putBoolean("indigo_raw_on", v).apply()
    var indigoFrameCount: Int
        get() = p.getInt("indigo_frames", 16).coerceIn(4, 32)
        set(v) = p.edit().putInt("indigo_frames", v).apply()
    var rawSuperResScale: Int
        get() = p.getInt("raw_sr_scale", 10) // 10=1.0x (12MP), 15=1.5x (~27MP)
        set(v) = p.edit().putInt("raw_sr_scale", v).apply()
    var saveLinearDng: Boolean
        get() = p.getBoolean("save_linear_dng", false)
        set(v) = p.edit().putBoolean("save_linear_dng", v).apply()

    val theme: AppTheme get() = AppTheme.entries[themeIndex]
}
