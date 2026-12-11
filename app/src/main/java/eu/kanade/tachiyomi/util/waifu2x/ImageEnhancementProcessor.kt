@file:Suppress("ktlint:standard:max-line-length")

package eu.kanade.tachiyomi.util.waifu2x

import android.app.Application
import android.graphics.Bitmap
import coil3.request.Options
import eu.kanade.tachiyomi.data.coil.chapterId
import eu.kanade.tachiyomi.data.coil.enhanced
import eu.kanade.tachiyomi.data.coil.mangaId
import eu.kanade.tachiyomi.data.coil.pageIndex
import eu.kanade.tachiyomi.data.coil.pageVariant
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.realCuganEnabled
import eu.kanade.tachiyomi.ui.reader.setting.realCuganFp16Arithmetic
import eu.kanade.tachiyomi.ui.reader.setting.realCuganMaxSizeHeight
import eu.kanade.tachiyomi.ui.reader.setting.realCuganMaxSizeWidth
import eu.kanade.tachiyomi.ui.reader.setting.realCuganModel
import eu.kanade.tachiyomi.ui.reader.setting.realCuganNoiseLevel
import eu.kanade.tachiyomi.ui.reader.setting.realCuganPerformanceMode
import eu.kanade.tachiyomi.ui.reader.setting.realCuganPrecision
import eu.kanade.tachiyomi.ui.reader.setting.realCuganProcessingBackend
import eu.kanade.tachiyomi.ui.reader.setting.realCuganScale
import eu.kanade.tachiyomi.ui.reader.setting.realCuganSkipMaxSizeHeight
import eu.kanade.tachiyomi.ui.reader.setting.realCuganSkipMaxSizeWidth
import eu.kanade.tachiyomi.ui.reader.setting.realCuganTileSize
import eu.kanade.tachiyomi.ui.reader.setting.realEsrganStyle
import eu.kanade.tachiyomi.util.image.ImageFilter
import eu.kanade.tachiyomi.util.system.GLUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Isolated image enhancement processor invoked by [eu.kanade.tachiyomi.data.coil.TachiyomiImageDecoder].
 */
internal object ImageEnhancementProcessor {

    fun shouldDecodeAtSourceResolution(options: Options): Boolean {
        return options.enhanced &&
            options.mangaId != -1L &&
            options.chapterId != -1L &&
            options.pageIndex != -1 &&
            runCatching { Injekt.get<ReaderPreferences>().realCuganEnabled().get() }
                .getOrDefault(false)
    }

    fun decodeCached(options: Options): Bitmap? {
        if (!options.enhanced) return null

        val mangaId = options.mangaId
        val chapterId = options.chapterId
        val pageIndex = options.pageIndex
        if (mangaId == -1L || chapterId == -1L || pageIndex == -1) return null

        val preferences = Injekt.get<ReaderPreferences>()
        if (!preferences.realCuganEnabled().get()) return null

        val context = Injekt.get<Application>()
        ImageEnhancementCache.init(context)
        val configHash = ImageEnhancementCache.getConfigHash(preferences)
        val cachedFile = ImageEnhancementCache.getCachedImage(
            mangaId,
            chapterId,
            pageIndex,
            configHash,
            options.pageVariant,
        ) ?: return null

        val cachedBitmap = ImageEnhancementCache.decodeCachedImage(cachedFile)
        if (cachedBitmap != null && ImageEnhancementCache.isDisplayable(cachedBitmap)) {
            logcat(LogPriority.DEBUG) {
                "ImageEnhancementProcessor: Page $pageIndex/${options.pageVariant} served from enhanced cache"
            }
            return cachedBitmap
        }

        cachedBitmap?.recycle()
        ImageEnhancementCache.removeCachedImage(
            mangaId,
            chapterId,
            pageIndex,
            configHash,
            options.pageVariant,
        )
        return null
    }

    fun markSkipped(options: Options) {
        if (!options.enhanced || options.mangaId == -1L || options.chapterId == -1L || options.pageIndex < 0) return
        val preferences = Injekt.get<ReaderPreferences>()
        ImageEnhancementCache.saveSkippedToCache(
            options.mangaId,
            options.chapterId,
            options.pageIndex,
            ImageEnhancementCache.getConfigHash(preferences),
            options.pageVariant,
        )
    }

    /**
     * Runs upscaling on [sourceBitmap] when [options.enhanced] is enabled and queues the result
     * for disk caching. Returns either the cached replacement bitmap (recycling [sourceBitmap])
     * or [sourceBitmap] itself.
     */
    suspend fun enhanceIfNeeded(sourceBitmap: Bitmap, options: Options): Bitmap {
        if (!options.enhanced) return sourceBitmap
        val preferences = Injekt.get<ReaderPreferences>()
        if (!preferences.realCuganEnabled().get()) return sourceBitmap

        val mangaId = options.mangaId
        val chapterId = options.chapterId
        val pageIndex = options.pageIndex
        val pageVariant = options.pageVariant
        if (mangaId == -1L || chapterId == -1L || pageIndex == -1) return sourceBitmap

        val context = Injekt.get<Application>()
        ImageEnhancementCache.init(context)
        val configHash = ImageEnhancementCache.getConfigHash(preferences)

        val cachedFile = ImageEnhancementCache.getCachedImage(
            mangaId,
            chapterId,
            pageIndex,
            configHash,
            pageVariant,
        )
        if (cachedFile != null) {
            try {
                val cachedBitmap = ImageEnhancementCache.decodeCachedImage(cachedFile)
                if (cachedBitmap != null && ImageEnhancementCache.isDisplayable(cachedBitmap)) {
                    sourceBitmap.recycle()
                    return cachedBitmap
                } else {
                    cachedBitmap?.recycle()
                    ImageEnhancementCache.removeCachedImage(
                        mangaId,
                        chapterId,
                        pageIndex,
                        configHash,
                        pageVariant,
                    )
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "ImageEnhancementProcessor: Failed to decode cached enhanced image" }
            }
        }

        try {
            val model = preferences.realCuganModel().get()
            val realEsrganStyle = preferences.realEsrganStyle().get()
            val noise = preferences.realCuganNoiseLevel().get()
            val scale = preferences.realCuganScale().get()

            val processMaxWidth = preferences.realCuganMaxSizeWidth().get()
            val processMaxHeight = preferences.realCuganMaxSizeHeight().get()
            val skipMaxWidth = preferences.realCuganSkipMaxSizeWidth().get()
            val skipMaxHeight = preferences.realCuganSkipMaxSizeHeight().get()
            var shouldSkipEnhancement = false

            val exceedsSkipLimit =
                (skipMaxWidth > 0 && sourceBitmap.width > skipMaxWidth) ||
                    (skipMaxHeight > 0 && sourceBitmap.height > skipMaxHeight)

            if (exceedsSkipLimit) {
                logcat(LogPriority.DEBUG) {
                    "ImageEnhancementProcessor: Skipping page $pageIndex - ${sourceBitmap.width}x${sourceBitmap.height} exceeds ${skipMaxWidth}x$skipMaxHeight"
                }
                ImageEnhancementCache.saveSkippedToCache(
                    mangaId,
                    chapterId,
                    pageIndex,
                    configHash,
                    pageVariant,
                )
                shouldSkipEnhancement = true
            }

            val perfMode = preferences.realCuganPerformanceMode().get()
            val tileSleepMs = when (perfMode) {
                1 -> 5
                2 -> 15
                else -> 0
            }
            val tileSize = preferences.realCuganTileSize().get().coerceAtLeast(32)
            val fp16Arithmetic = preferences.realCuganFp16Arithmetic().get()

            val effectiveScale = ImageEnhancementCache.getEffectiveScale(
                model,
                scale,
                realEsrganStyle,
            )
            val processingBackend = Waifu2x.resolveProcessingBackend(
                preferences.realCuganProcessingBackend().get(),
                model,
                effectiveScale,
            )
            val precision = Waifu2x.resolvePrecision(
                preferences.realCuganPrecision().get(),
                processingBackend,
                model,
                effectiveScale,
                realEsrganStyle,
            )
            if (processingBackend != Waifu2x.PROCESSING_BACKEND_VULKAN &&
                !Waifu2x.isQualcommNpuModelSupported(model, effectiveScale)
            ) {
                shouldSkipEnhancement = true
            }

            var enhancementInput = sourceBitmap
            try {
                if (!shouldSkipEnhancement) {
                    val hasProcessMaxResolution = processMaxWidth > 0 || processMaxHeight > 0
                    val widthRatio = if (processMaxWidth > 0) {
                        processMaxWidth / sourceBitmap.width.toFloat()
                    } else {
                        Float.POSITIVE_INFINITY
                    }
                    val heightRatio = if (processMaxHeight > 0) {
                        processMaxHeight / sourceBitmap.height.toFloat()
                    } else {
                        Float.POSITIVE_INFINITY
                    }
                    val ratio = if (hasProcessMaxResolution) {
                        min(widthRatio, heightRatio)
                    } else {
                        1f
                    }

                    if (ratio in 0f..<1f) {
                        val newWidth = max(1, (sourceBitmap.width * ratio).roundToInt())
                        val newHeight = max(1, (sourceBitmap.height * ratio).roundToInt())
                        val scaledBitmap = nativeScaleBitmap(sourceBitmap, newWidth, newHeight)
                        if (scaledBitmap != sourceBitmap) {
                            enhancementInput = scaledBitmap
                        }
                    }
                }

                if (shouldSkipEnhancement) {
                    markSkipped(options)
                } else {
                    currentCoroutineContext().ensureActive()
                    val initialized = when (model) {
                        0 -> Waifu2x.initRealCugan(
                            context,
                            noise,
                            effectiveScale,
                            isPro = false,
                            tileSleepMs = tileSleepMs,
                            tileSize = tileSize,
                            precision = precision,
                            fp16Arithmetic = fp16Arithmetic,
                            processingBackend = processingBackend,
                        )
                        1 -> Waifu2x.initRealCugan(
                            context,
                            noise,
                            effectiveScale,
                            isPro = true,
                            tileSleepMs = tileSleepMs,
                            tileSize = tileSize,
                            precision = precision,
                            fp16Arithmetic = fp16Arithmetic,
                            processingBackend = processingBackend,
                        )
                        Waifu2x.MODEL_REAL_ESRGAN_ANIME -> Waifu2x.initRealESRGAN(
                            context,
                            effectiveScale,
                            style = realEsrganStyle,
                            tileSleepMs = tileSleepMs,
                            tileSize = tileSize,
                            precision = precision,
                            fp16Arithmetic = fp16Arithmetic,
                            processingBackend = processingBackend,
                        )
                        3 -> Waifu2x.initNose(
                            context,
                            tileSleepMs = tileSleepMs,
                            tileSize = tileSize,
                            precision = precision,
                            fp16Arithmetic = fp16Arithmetic,
                        )
                        4 -> Waifu2x.initWaifu2x(
                            context,
                            noise,
                            effectiveScale,
                            tileSleepMs = tileSleepMs,
                            tileSize = tileSize,
                            precision = precision,
                            fp16Arithmetic = fp16Arithmetic,
                        )
                        5 -> Waifu2x.initWaifu2xUpconv7(
                            context,
                            noise,
                            effectiveScale,
                            tileSleepMs = tileSleepMs,
                            tileSize = tileSize,
                            precision = precision,
                            fp16Arithmetic = fp16Arithmetic,
                        )
                        else -> if (Waifu2x.isW2xExModel(model)) {
                            Waifu2x.initW2xEx(
                                context,
                                model,
                                scale = effectiveScale,
                                tileSleepMs = tileSleepMs,
                                tileSize = tileSize,
                                precision = precision,
                                fp16Arithmetic = fp16Arithmetic,
                                processingBackend = processingBackend,
                            )
                        } else {
                            Waifu2x.initRealCugan(
                                context,
                                noise,
                                effectiveScale,
                                tileSleepMs = tileSleepMs,
                                tileSize = tileSize,
                                precision = precision,
                                fp16Arithmetic = fp16Arithmetic,
                                processingBackend = processingBackend,
                            )
                        }
                    }

                    val processed = if (initialized) {
                        currentCoroutineContext().ensureActive()
                        ImageEnhancer.updateProcessingPhase(
                            mangaId,
                            chapterId,
                            pageIndex,
                            pageVariant,
                            ImageEnhancer.ProcessingPhase.ENHANCING,
                        )
                        when (model) {
                            0, 1 -> Waifu2x.processRealCugan(enhancementInput, pageIndex)
                            Waifu2x.MODEL_REAL_ESRGAN_ANIME -> Waifu2x.processRealESRGAN(enhancementInput, pageIndex)
                            3 -> Waifu2x.processNose(enhancementInput, pageIndex)
                            4, 5 -> Waifu2x.processWaifu2x(enhancementInput, pageIndex)
                            else -> if (Waifu2x.isW2xExModel(model)) {
                                Waifu2x.processW2xEx(enhancementInput, pageIndex)
                            } else {
                                Waifu2x.processRealCugan(enhancementInput, pageIndex)
                            }
                        }
                    } else {
                        null
                    }

                    if (processed != null) {
                        var result: Bitmap = processed
                        var ownsResult = true
                        try {
                            currentCoroutineContext().ensureActive()
                            result = ImageFilter.applyInkFilterIfEnabled(processed, preferences)
                            if (result !== processed && !processed.isRecycled) {
                                processed.recycle()
                            }

                            val textureLimit = GLUtil.DEVICE_TEXTURE_LIMIT
                            if (result.width > textureLimit || result.height > textureLimit) {
                                val ratio = min(
                                    textureLimit.toFloat() / result.width,
                                    textureLimit.toFloat() / result.height,
                                )
                                val newWidth = (result.width * ratio).toInt().coerceAtLeast(1)
                                val newHeight = (result.height * ratio).toInt().coerceAtLeast(1)
                                val downscaled = nativeScaleBitmap(result, newWidth, newHeight)
                                if (downscaled != result) {
                                    result.recycle()
                                    result = downscaled
                                }
                            }

                            if (ImageEnhancementCache.isDisplayable(result)) {
                                ownsResult = false
                                ImageEnhancer.updateProcessingPhase(
                                    mangaId,
                                    chapterId,
                                    pageIndex,
                                    pageVariant,
                                    ImageEnhancer.ProcessingPhase.SAVING,
                                )
                                ImageEnhancementCache.enqueueSaveToCache(
                                    mangaId,
                                    chapterId,
                                    pageIndex,
                                    configHash,
                                    result,
                                    pageVariant,
                                )
                            } else {
                                logcat(LogPriority.ERROR) {
                                    "ImageEnhancementProcessor: Page $pageIndex/$pageVariant produced a nearly transparent result, keeping original image"
                                }
                            }
                        } finally {
                            if (ownsResult && result !== sourceBitmap && !result.isRecycled) {
                                result.recycle()
                            }
                        }
                    } else {
                        currentCoroutineContext().ensureActive()
                        markSkipped(options)
                        logcat(LogPriority.WARN) {
                            "ImageEnhancementProcessor: Enhancement unavailable for page $pageIndex/$pageVariant; keeping original"
                        }
                    }
                }
            } finally {
                if (enhancementInput !== sourceBitmap && !enhancementInput.isRecycled) {
                    enhancementInput.recycle()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            markSkipped(options)
            logcat(LogPriority.ERROR, e) { "ImageEnhancementProcessor: Failed to enhance image on-the-fly" }
        } catch (e: OutOfMemoryError) {
            markSkipped(options)
            logcat(LogPriority.ERROR, e) { "ImageEnhancementProcessor: Not enough memory; keeping original" }
        }

        return sourceBitmap
    }

    private fun nativeScaleBitmap(
        source: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap {
        if (source.width == targetWidth && source.height == targetHeight) return source
        return Waifu2x.scaleBitmapNative(
            source,
            max(1, targetWidth),
            max(1, targetHeight),
        ) ?: Bitmap.createScaledBitmap(
            source,
            max(1, targetWidth),
            max(1, targetHeight),
            true,
        )
    }
}
