package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.realCuganEnabled
import eu.kanade.tachiyomi.ui.reader.setting.realCuganFp16Arithmetic
import eu.kanade.tachiyomi.ui.reader.setting.realCuganMaxSizeHeight
import eu.kanade.tachiyomi.ui.reader.setting.realCuganMaxSizeWidth
import eu.kanade.tachiyomi.ui.reader.setting.realCuganModel
import eu.kanade.tachiyomi.ui.reader.setting.realCuganNoiseLevel
import eu.kanade.tachiyomi.ui.reader.setting.realCuganPerformanceMode
import eu.kanade.tachiyomi.ui.reader.setting.realCuganPrecision
import eu.kanade.tachiyomi.ui.reader.setting.realCuganPreloadSize
import eu.kanade.tachiyomi.ui.reader.setting.realCuganProcessingBackend
import eu.kanade.tachiyomi.ui.reader.setting.realCuganScale
import eu.kanade.tachiyomi.ui.reader.setting.realCuganShowStatus
import eu.kanade.tachiyomi.ui.reader.setting.realCuganSkipMaxSizeHeight
import eu.kanade.tachiyomi.ui.reader.setting.realCuganSkipMaxSizeWidth
import eu.kanade.tachiyomi.ui.reader.setting.realCuganTileSize
import eu.kanade.tachiyomi.ui.reader.setting.realEsrganStyle
import eu.kanade.tachiyomi.util.mediatek.MediaTekNpu
import eu.kanade.tachiyomi.util.npu.NpuModelStatus
import eu.kanade.tachiyomi.util.qnn.QnnModelContexts
import eu.kanade.tachiyomi.util.waifu2x.Waifu2x
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.SettingsItemsPaddings
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import androidx.compose.ui.res.stringResource as androidStringResource

@Composable
internal fun ImageEnhancementSection(preferences: ReaderPreferences) {
    val realCuganEnabled by preferences.realCuganEnabled().collectAsState()

    CheckboxItem(
        label = androidStringResource(R.string.reader_image_enhancement),
        checked = realCuganEnabled,
        onClick = {
            preferences.realCuganEnabled().set(!realCuganEnabled)
        },
    )
    if (!realCuganEnabled) return

    val realCuganModel by preferences.realCuganModel().collectAsState()
    val realEsrganStyle by preferences.realEsrganStyle().collectAsState()
    val realCuganNoiseLevel by preferences.realCuganNoiseLevel().collectAsState()
    val realCuganScale by preferences.realCuganScale().collectAsState()
    val processingBackend by preferences.realCuganProcessingBackend().collectAsState()
    val precision by preferences.realCuganPrecision().collectAsState()
    val fp16Supported by QnnModelContexts.fp16Supported.collectAsState()
    val npuDeviceAvailable = remember { Waifu2x.isQualcommNpuAvailable() }
    val mediaTekDeviceAvailable = remember { MediaTekNpu.isDeviceSupported() }
    val useQualcommNpu = processingBackend == Waifu2x.PROCESSING_BACKEND_QUALCOMM_NPU
    val useMediaTekNpu = processingBackend == Waifu2x.PROCESSING_BACKEND_MEDIATEK_NPU
    val useNpu = useQualcommNpu || useMediaTekNpu
    val context = LocalContext.current.applicationContext
    val qnnModelName = if (useNpu) {
        Waifu2x.qnnModelName(realCuganModel, realCuganScale, realCuganNoiseLevel, realEsrganStyle)
    } else {
        null
    }
    val qnnPreparationStates by QnnModelContexts.states.collectAsState()
    val mediaTekPreparationStates by MediaTekNpu.states.collectAsState()
    val preparationStates = if (useMediaTekNpu) mediaTekPreparationStates else qnnPreparationStates
    val preparationKey = qnnModelName?.let {
        if (useQualcommNpu) QnnModelContexts.stateKey(it, precision) else it
    }
    var preparationRetry by remember { mutableStateOf(0) }
    LaunchedEffect(processingBackend, qnnModelName, precision, preparationRetry) {
        val modelName = qnnModelName ?: return@LaunchedEffect
        withContext(Dispatchers.IO) {
            if (useMediaTekNpu) {
                MediaTekNpu.prepare(context, modelName, retry = preparationRetry > 0)
            } else {
                val supported = QnnModelContexts.detectFp16Support(context)
                if (precision !in QnnModelContexts.supportedPrecisions(modelName)) return@withContext
                if (supported == false && precision == 0 && QnnModelContexts.supportsW8a8(modelName)) {
                    preferences.realCuganPrecision().set(QnnModelContexts.PRECISION_W8A8)
                    return@withContext
                }
                QnnModelContexts.prepare(context, modelName, retry = preparationRetry > 0, precision = precision)
            }
        }
    }

    LaunchedEffect(useNpu, realCuganModel, realCuganScale) {
        if (useNpu) {
            if (
                realCuganModel != 0 &&
                realCuganModel != 1 &&
                realCuganModel != Waifu2x.MODEL_REAL_ESRGAN_ANIME &&
                realCuganModel != Waifu2x.MODEL_W2XEX_PHOTO_SMALL &&
                realCuganModel != Waifu2x.MODEL_SPAN_NOMOSUNI_PHOTO
            ) {
                preferences.realCuganModel().set(0)
            }
            if (
                (realCuganModel == 1 && realCuganScale !in 2..3) ||
                (realCuganModel != 1 && realCuganScale != 2)
            ) {
                preferences.realCuganScale().set(2)
            }
        }
    }
    LaunchedEffect(realCuganModel, realCuganNoiseLevel) {
        if (realCuganModel == 1 && realCuganNoiseLevel !in setOf(0, 3, 4)) {
            preferences.realCuganNoiseLevel().set(3)
        }
    }

    UpscaleChipRow(androidStringResource(R.string.reader_processing_backend)) {
        FilterChip(
            selected = processingBackend == Waifu2x.PROCESSING_BACKEND_VULKAN,
            onClick = {
                preferences.realCuganProcessingBackend().set(Waifu2x.PROCESSING_BACKEND_VULKAN)
            },
            label = { Text(androidStringResource(R.string.reader_backend_vulkan)) },
        )
        FilterChip(
            selected = useQualcommNpu,
            onClick = {
                preferences.realCuganProcessingBackend().set(Waifu2x.PROCESSING_BACKEND_QUALCOMM_NPU)
            },
            enabled = npuDeviceAvailable,
            label = { Text(androidStringResource(R.string.reader_backend_qualcomm_npu)) },
        )
        FilterChip(
            selected = useMediaTekNpu,
            onClick = {
                preferences.realCuganProcessingBackend().set(Waifu2x.PROCESSING_BACKEND_MEDIATEK_NPU)
            },
            enabled = mediaTekDeviceAvailable,
            label = { Text(androidStringResource(R.string.reader_backend_mediatek_npu)) },
        )
    }

    UpscaleChipRow(androidStringResource(R.string.reader_model)) {
        val models = if (useNpu) {
            listOf(
                0 to "Real-CUGAN SE",
                1 to "Real-CUGAN Pro",
                Waifu2x.MODEL_REAL_ESRGAN_ANIME to "Real-ESRGAN",
                Waifu2x.MODEL_W2XEX_PHOTO_SMALL to "W2xEX Photo Small",
                Waifu2x.MODEL_SPAN_NOMOSUNI_PHOTO to "SPAN NomosUni Photo",
            )
        } else {
            listOf(
                0 to "Real-CUGAN SE",
                1 to "Real-CUGAN Pro",
                Waifu2x.MODEL_REAL_ESRGAN_ANIME to "Real-ESRGAN",
                3 to "Real-CUGAN Nose",
                4 to "Waifu2x",
                5 to "Waifu2x (Fast)",
                6 to "W2xEX Universal Fast",
                8 to "W2xEX Omni Mini V2",
                Waifu2x.MODEL_W2XEX_PHOTO_SMALL to "W2xEX Photo Small",
                16 to "AnimeJaNai v2 UltraCompact",
                18 to "sudo UltraCompact",
                Waifu2x.MODEL_SPAN_NOMOSUNI_PHOTO to "SPAN NomosUni Photo",
            )
        }
        models.map { (modelId, name) ->
            FilterChip(
                selected = realCuganModel == modelId,
                onClick = { preferences.realCuganModel().set(modelId) },
                label = { Text(name) },
            )
        }
    }

    if (qnnModelName != null) {
        val status = preparationStates[preparationKey]
        Text(
            text = when (status) {
                is NpuModelStatus.Ready -> androidStringResource(R.string.reader_npu_model_ready)
                is NpuModelStatus.Failed -> if (useQualcommNpu && fp16Supported == false &&
                    !QnnModelContexts.supportsW8a8(qnnModelName)
                ) {
                    androidStringResource(R.string.reader_npu_model_requires_fp16)
                } else {
                    androidStringResource(R.string.reader_npu_model_failed)
                }
                else -> androidStringResource(R.string.reader_npu_model_preparing)
            },
            modifier = Modifier.padding(horizontal = 24.dp),
            style = MaterialTheme.typography.bodySmall,
        )
        if (status is NpuModelStatus.Failed) {
            TextButton(onClick = { preparationRetry++ }, modifier = Modifier.padding(horizontal = 12.dp)) {
                Text(stringResource(MR.strings.action_retry))
            }
        }
    }

    if (realCuganModel == Waifu2x.MODEL_REAL_ESRGAN_ANIME) {
        UpscaleChipRow(androidStringResource(R.string.reader_model_style)) {
            listOf(
                Waifu2x.REAL_ESRGAN_STYLE_ANIME to "Anime",
                Waifu2x.REAL_ESRGAN_STYLE_PHOTO to "Photo",
            ).map { (style, name) ->
                FilterChip(
                    selected = realEsrganStyle == style,
                    onClick = { preferences.realEsrganStyle().set(style) },
                    label = { Text(name) },
                )
            }
        }
    }

    if (realCuganModel == 0 || realCuganModel == 1 || realCuganModel == 4 || realCuganModel == 5) {
        val levels = if (realCuganModel == 1) {
            listOf(
                0 to androidStringResource(R.string.reader_none),
                3 to "3x",
                4 to androidStringResource(R.string.reader_conservative),
            )
        } else if (realCuganModel == 4) {
            listOf(0 to "1x", 1 to "2x", 2 to "3x")
        } else if (realCuganModel == 5) {
            listOf(0 to androidStringResource(R.string.reader_none), 1 to "1x", 2 to "2x", 3 to "3x")
        } else {
            listOf(
                0 to androidStringResource(R.string.reader_none),
                1 to "1x",
                2 to "2x",
                3 to "3x",
                4 to androidStringResource(R.string.reader_conservative),
            )
        }

        UpscaleChipRow(androidStringResource(R.string.reader_denoise_level)) {
            levels.map { (index, name) ->
                FilterChip(
                    selected = realCuganNoiseLevel == index,
                    onClick = { preferences.realCuganNoiseLevel().set(index) },
                    label = { Text(name) },
                )
            }
        }
    }

    val fixedW2xExScale = Waifu2x.w2xExScaleFor(realCuganModel)
    if (
        (useNpu && realCuganModel != 1) ||
        realCuganModel == 3 || realCuganModel == 4 || realCuganModel == 5 ||
        (realCuganModel == Waifu2x.MODEL_REAL_ESRGAN_ANIME && realEsrganStyle == Waifu2x.REAL_ESRGAN_STYLE_PHOTO) ||
        fixedW2xExScale == 2
    ) {
        UpscaleChipRow(androidStringResource(R.string.reader_scale_factor)) {
            FilterChip(
                selected = true,
                onClick = {},
                label = {
                    Text(
                        if (fixedW2xExScale == 4) {
                            "4x"
                        } else {
                            androidStringResource(R.string.reader_scale_fixed_2x)
                        },
                    )
                },
            )
        }
    } else if (fixedW2xExScale == 4) {
        UpscaleChipRow(androidStringResource(R.string.reader_scale_factor)) {
            FilterChip(
                selected = true,
                onClick = {},
                label = { Text("4x") },
            )
        }
    } else if (realCuganModel == 1) {
        UpscaleChipRow(androidStringResource(R.string.reader_scale_factor)) {
            listOf(2, 3).map { scale ->
                FilterChip(
                    selected = realCuganScale == scale,
                    onClick = { preferences.realCuganScale().set(scale) },
                    label = { Text("${scale}x") },
                )
            }
        }
    } else {
        UpscaleChipRow(androidStringResource(R.string.reader_scale_factor)) {
            listOf(2, 3, 4).map { scale ->
                FilterChip(
                    selected = realCuganScale == scale,
                    onClick = { preferences.realCuganScale().set(scale) },
                    label = { Text("${scale}x") },
                )
            }
        }
    }

    UpscaleChipRow(androidStringResource(R.string.reader_preload_pages)) {
        val realCuganPreloadSize by preferences.realCuganPreloadSize().collectAsState()
        listOf(1, 2, 3, 5, 8, 12, 16).map { size ->
            FilterChip(
                selected = realCuganPreloadSize == size,
                onClick = { preferences.realCuganPreloadSize().set(size) },
                label = { Text(androidStringResource(R.string.reader_preload_pages_value, size)) },
            )
        }
    }

    if (!useNpu) {
        UpscaleChipRow(androidStringResource(R.string.reader_gpu_performance_mode)) {
            val performanceMode by preferences.realCuganPerformanceMode().collectAsState()
            listOf(
                0 to androidStringResource(R.string.reader_gpu_performance_high),
                1 to androidStringResource(R.string.reader_gpu_performance_balanced),
                2 to androidStringResource(R.string.reader_gpu_performance_power_saving),
            ).map { (value, name) ->
                FilterChip(
                    selected = performanceMode == value,
                    onClick = { preferences.realCuganPerformanceMode().set(value) },
                    label = { Text(name) },
                )
            }
        }

        UpscaleChipRow(androidStringResource(R.string.reader_tile_size)) {
            val tileSize by preferences.realCuganTileSize().collectAsState()
            listOf(64, 96, 128, 192, 256).map { value ->
                FilterChip(
                    selected = tileSize == value,
                    onClick = { preferences.realCuganTileSize().set(value) },
                    label = { Text(value.toString()) },
                )
            }
        }
    }

    val supportedPrecisions = when {
        useQualcommNpu -> QnnModelContexts.supportedPrecisions(qnnModelName)
        useMediaTekNpu -> listOf(0)
        else -> listOf(0, 1, 3)
    }
    LaunchedEffect(processingBackend, qnnModelName, precision) {
        if (precision !in supportedPrecisions) {
            preferences.realCuganPrecision().set(
                Waifu2x.resolvePrecision(
                    precision,
                    processingBackend,
                    realCuganModel,
                    realCuganScale,
                    realEsrganStyle,
                ),
            )
        }
    }
    UpscaleChipRow(androidStringResource(R.string.reader_precision)) {
        listOf(
            0 to androidStringResource(R.string.reader_precision_fp16),
            1 to androidStringResource(R.string.reader_precision_fp32),
            3 to androidStringResource(R.string.reader_precision_bf16),
            QnnModelContexts.PRECISION_W8A8 to "INT8 (W8A8)",
        ).filter { (value, _) -> value in supportedPrecisions }.map { (value, name) ->
            FilterChip(
                selected = precision == value,
                enabled = !(useQualcommNpu && value == 0 && fp16Supported == false),
                onClick = { preferences.realCuganPrecision().set(value) },
                label = { Text(name) },
            )
        }
    }

    if (!useNpu && precision == 0) {
        CheckboxItem(
            label = androidStringResource(R.string.reader_fp16_arithmetic),
            pref = preferences.realCuganFp16Arithmetic(),
        )
    }

    val processMaxWidth by preferences.realCuganMaxSizeWidth().collectAsState()
    val processMaxHeight by preferences.realCuganMaxSizeHeight().collectAsState()
    ResolutionLimitFields(
        heading = androidStringResource(R.string.reader_processing_resolution),
        width = processMaxWidth,
        height = processMaxHeight,
        onWidthChange = { preferences.realCuganMaxSizeWidth().set(it) },
        onHeightChange = { preferences.realCuganMaxSizeHeight().set(it) },
    )

    val skipMaxWidth by preferences.realCuganSkipMaxSizeWidth().collectAsState()
    val skipMaxHeight by preferences.realCuganSkipMaxSizeHeight().collectAsState()
    ResolutionLimitFields(
        heading = androidStringResource(R.string.reader_max_resolution),
        width = skipMaxWidth,
        height = skipMaxHeight,
        onWidthChange = { preferences.realCuganSkipMaxSizeWidth().set(it) },
        onHeightChange = { preferences.realCuganSkipMaxSizeHeight().set(it) },
    )

    CheckboxItem(
        label = androidStringResource(R.string.reader_show_processing_status),
        pref = preferences.realCuganShowStatus(),
    )
}

@Composable
private fun UpscaleChipRow(
    label: String,
    content: @Composable FlowRowScope.() -> Unit,
) {
    Column {
        HeadingItem(label)
        FlowRow(
            modifier = Modifier.padding(
                start = SettingsItemsPaddings.Horizontal,
                top = 0.dp,
                end = SettingsItemsPaddings.Horizontal,
                bottom = SettingsItemsPaddings.Vertical,
            ),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            content = content,
        )
    }
}

@Composable
private fun ResolutionLimitFields(
    heading: String,
    width: Int,
    height: Int,
    onWidthChange: (Int) -> Unit,
    onHeightChange: (Int) -> Unit,
) {
    Column {
        HeadingItem(heading)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ResolutionNumberField(
                modifier = Modifier.weight(1f),
                value = width,
                onValueChange = onWidthChange,
                label = androidStringResource(R.string.reader_resolution_width),
            )
            ResolutionNumberField(
                modifier = Modifier.weight(1f),
                value = height,
                onValueChange = onHeightChange,
                label = androidStringResource(R.string.reader_resolution_height),
            )
        }
    }
}

@Composable
private fun ResolutionNumberField(
    value: Int,
    onValueChange: (Int) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
) {
    var text by remember { mutableStateOf(value.toResolutionText()) }

    LaunchedEffect(value) {
        val normalized = value.toResolutionText()
        if (text != normalized && (text.toIntOrNull() ?: 0) != value) {
            text = normalized
        }
    }

    OutlinedTextField(
        modifier = modifier,
        value = text,
        onValueChange = { raw ->
            val filtered = raw.filter(Char::isDigit)
            text = filtered
            onValueChange(filtered.toIntOrNull() ?: 0)
        },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
    )
}

private fun Int.toResolutionText(): String = if (this == 0) "" else toString()
