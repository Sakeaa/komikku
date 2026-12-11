package eu.kanade.tachiyomi.ui.reader.setting

import eu.kanade.tachiyomi.util.waifu2x.Waifu2x
import tachiyomi.core.common.preference.Preference

private const val FIRST_CUSTOM_MODEL_ID = 1000
private val REMOVED_ENHANCEMENT_MODELS = setOf(7, 10, 11, 12, 13, 14, 15, 17)

internal fun ReaderPreferences.normalizeImageEnhancementPreferences() {
    val model = preferenceStore.getInt("pref_realcugan_model", 0)
    val selectedModel = model.get()
    if (selectedModel == 20) {
        // Retired HFA2Real selection: use Real-ESRGAN, supported by both backends.
        model.set(2)
        preferenceStore.getInt("pref_realcugan_scale", 2).set(2)
    } else if (selectedModel in REMOVED_ENHANCEMENT_MODELS || selectedModel >= FIRST_CUSTOM_MODEL_ID) {
        model.set(8)
    }
}

fun ReaderPreferences.waifu2xEnabled(): Preference<Boolean> =
    preferenceStore.getBoolean("pref_waifu2x_enabled", false)

fun ReaderPreferences.waifu2xNoiseLevel(): Preference<Int> =
    preferenceStore.getInt("pref_waifu2x_noise_level", 2)

fun ReaderPreferences.anime4kEnabled(): Preference<Boolean> =
    preferenceStore.getBoolean("pref_anime4k_enabled", false)

fun ReaderPreferences.anime4kMode(): Preference<Int> =
    preferenceStore.getInt("pref_anime4k_mode", 0)

fun ReaderPreferences.realCuganEnabled(): Preference<Boolean> =
    preferenceStore.getBoolean("pref_realcugan_enabled", false)

fun ReaderPreferences.realCuganNoiseLevel(): Preference<Int> =
    preferenceStore.getInt("pref_realcugan_noise_level", 0)

fun ReaderPreferences.realCuganScale(): Preference<Int> =
    preferenceStore.getInt("pref_realcugan_scale", 2)

fun ReaderPreferences.realCuganModel(): Preference<Int> =
    preferenceStore.getInt("pref_realcugan_model", 0)

fun ReaderPreferences.realEsrganStyle(): Preference<Int> =
    preferenceStore.getInt("pref_realesrgan_style", 0)

fun ReaderPreferences.realCuganPreloadSize(): Preference<Int> =
    preferenceStore.getInt("pref_realcugan_preload_size", 16)

fun ReaderPreferences.realCuganProEnabled(): Preference<Boolean> =
    preferenceStore.getBoolean("pref_realcugan_pro_enabled", false)

fun ReaderPreferences.realCuganPerformanceMode(): Preference<Int> =
    preferenceStore.getInt("pref_realcugan_performance_mode", 0)

fun ReaderPreferences.realCuganTileSize(): Preference<Int> =
    preferenceStore.getInt("pref_realcugan_tile_size", 128)

fun ReaderPreferences.realCuganPrecision(): Preference<Int> =
    preferenceStore.getInt("pref_realcugan_precision", 0)

fun ReaderPreferences.realCuganProcessingBackend(): Preference<Int> =
    preferenceStore.getInt(
        "pref_realcugan_processing_backend",
        Waifu2x.defaultProcessingBackend(),
    )

fun ReaderPreferences.realCuganFp16Arithmetic(): Preference<Boolean> =
    preferenceStore.getBoolean("pref_realcugan_fp16_arithmetic", false)

fun ReaderPreferences.realCuganMaxSizeWidth(): Preference<Int> =
    preferenceStore.getInt("pref_realcugan_max_size_width", 1600)

fun ReaderPreferences.realCuganMaxSizeHeight(): Preference<Int> =
    preferenceStore.getInt("pref_realcugan_max_size_height", 1600)

fun ReaderPreferences.realCuganSkipMaxSizeWidth(): Preference<Int> =
    preferenceStore.getInt("pref_realcugan_skip_max_size_width", 0)

fun ReaderPreferences.realCuganSkipMaxSizeHeight(): Preference<Int> =
    preferenceStore.getInt("pref_realcugan_skip_max_size_height", 0)

fun ReaderPreferences.realCuganShowStatus(): Preference<Boolean> =
    preferenceStore.getBoolean("pref_realcugan_show_status", false)

fun ReaderPreferences.inkFilter(): Preference<Boolean> =
    preferenceStore.getBoolean("ink_filter", false)

fun ReaderPreferences.inkBleedingIntensity(): Preference<Int> =
    preferenceStore.getInt("ink_bleeding_intensity", 0)

fun ReaderPreferences.inkBumpIntensity(): Preference<Int> =
    preferenceStore.getInt("ink_bump_intensity", 0)

fun ReaderPreferences.inkOriginalIntensity(): Preference<Int> =
    preferenceStore.getInt("ink_original_intensity", 0)
