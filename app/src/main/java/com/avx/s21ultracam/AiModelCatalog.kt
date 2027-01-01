package com.avx.s21ultracam

enum class AiCategory(val label: String) {
    DENOISE("Шумодав"),
    SUPER_RES("Зум и детали (SR)"),
    RESTORE("Реставрация (комбо)")
}

enum class AiDifficulty(val label: String, val colorHex: Int) {
    LIGHT("ЛЁГКАЯ", 0xFF1FA855.toInt()),
    MEDIUM("СРЕДНЯЯ", 0xFFF5A623.toInt()),
    HEAVY("ТЯЖЁЛАЯ", 0xFFE53935.toInt())
}

data class AiModelPreset(
    val id: String,
    val name: String,
    val category: AiCategory,
    val difficulty: AiDifficulty,
    val scaleLabel: String,
    val estSize: String,
    val bestFor: String,
    val summary: String,
    val repoUrl: String
)

object AiModelCatalog {
    val presets: List<AiModelPreset> = listOf(
        AiModelPreset(
            id = "realesr_lite",
            name = "Real-ESRGAN Lite / AnimeVideo",
            category = AiCategory.SUPER_RES,
            difficulty = AiDifficulty.LIGHT,
            scaleLabel = "2× / 4×",
            estSize = "~2.5–6 МБ",
            bestFor = "Быстрый тест и 10× зум",
            summary = "Самая быстрая сеть для первого теста пайплайна. Подтягивает края букв, решёток и дальних вывесок без сильного нагрева SD888.",
            repoUrl = "https://github.com/xinntao/Real-ESRGAN/releases"
        ),
        AiModelPreset(
            id = "realplksr_2x",
            name = "RealPLKSR 2× ONNX",
            category = AiCategory.SUPER_RES,
            difficulty = AiDifficulty.MEDIUM,
            scaleLabel = "2×",
            estSize = "~10–20 МБ",
            bestFor = "Фотореал · 1× / 3× / 10×",
            summary = "Современный фотореалистичный апскейлер в ONNX. Деликатно дорисовывает текстуру ткани, кирпича, листвы и мелкого текста.",
            repoUrl = "https://huggingface.co/darktable-org/upscale-realplksr-onnx"
        ),
        AiModelPreset(
            id = "nafnet_qnn",
            name = "NAFNet-DeNoise (Qualcomm)",
            category = AiCategory.DENOISE,
            difficulty = AiDifficulty.MEDIUM,
            scaleLabel = "1×",
            estSize = "w8a16 / float",
            bestFor = "Ночь · 1× / 3× / 10×",
            summary = "Официально экспортированный Qualcomm AI Hub шумодав под Snapdragon. Убирает ночную рябь в тенях, не превращая кадр в мыло.",
            repoUrl = "https://huggingface.co/qualcomm/NAFNet-DeNoise"
        ),
        AiModelPreset(
            id = "scunet",
            name = "SCUNet / NAFNet Restoration",
            category = AiCategory.RESTORE,
            difficulty = AiDifficulty.HEAVY,
            scaleLabel = "1×",
            estSize = "~25–60 МБ",
            bestFor = "Спасение шумных кропов",
            summary = "Тяжёлая гибридная сеть (Swin + CNN) для глубокого удаления шума, цветных пятен и артефактов сжатия. Работает медленнее, лучше для избранных кадров.",
            repoUrl = "https://huggingface.co/deepghs/image_restoration"
        )
    )
}
