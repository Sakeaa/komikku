package eu.kanade.tachiyomi.ui.reader.viewer

import android.app.Application
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.inkBleedingIntensity
import eu.kanade.tachiyomi.ui.reader.setting.inkBumpIntensity
import eu.kanade.tachiyomi.ui.reader.setting.inkFilter
import eu.kanade.tachiyomi.ui.reader.setting.inkOriginalIntensity
import eu.kanade.tachiyomi.ui.reader.setting.realCuganEnabled
import eu.kanade.tachiyomi.ui.reader.setting.realCuganFp16Arithmetic
import eu.kanade.tachiyomi.ui.reader.setting.realCuganMaxSizeHeight
import eu.kanade.tachiyomi.ui.reader.setting.realCuganMaxSizeWidth
import eu.kanade.tachiyomi.ui.reader.setting.realCuganModel
import eu.kanade.tachiyomi.ui.reader.setting.realCuganNoiseLevel
import eu.kanade.tachiyomi.ui.reader.setting.realCuganPrecision
import eu.kanade.tachiyomi.ui.reader.setting.realCuganPreloadSize
import eu.kanade.tachiyomi.ui.reader.setting.realCuganProcessingBackend
import eu.kanade.tachiyomi.ui.reader.setting.realCuganScale
import eu.kanade.tachiyomi.ui.reader.setting.realCuganShowStatus
import eu.kanade.tachiyomi.ui.reader.setting.realCuganSkipMaxSizeHeight
import eu.kanade.tachiyomi.ui.reader.setting.realCuganSkipMaxSizeWidth
import eu.kanade.tachiyomi.ui.reader.setting.realCuganTileSize
import eu.kanade.tachiyomi.ui.reader.setting.realEsrganStyle
import eu.kanade.tachiyomi.util.waifu2x.ImageEnhancementCache
import eu.kanade.tachiyomi.util.waifu2x.ImageEnhancer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Observes image enhancement preference changes and coordinates cancellation, cache clearing,
 * and viewer refresh for both Pager and Webtoon viewers.
 */
internal fun observeImageEnhancementPreferences(
    scope: CoroutineScope,
    readerPreferences: ReaderPreferences,
    onImagePropertyChanged: () -> Unit,
) {
    val appContext = Injekt.get<Application>()

    readerPreferences.realCuganEnabled().changes()
        .drop(1)
        .onEach {
            ImageEnhancer.cancelAll("realCuganEnabled changed")
            ImageEnhancementCache.clear(appContext)
            onImagePropertyChanged()
        }
        .launchIn(scope)

    readerPreferences.realCuganModel().changes()
        .drop(1)
        .onEach {
            ImageEnhancer.cancelAll("realCuganModel changed")
            ImageEnhancementCache.clear(appContext)
            onImagePropertyChanged()
        }
        .launchIn(scope)

    readerPreferences.realEsrganStyle().changes()
        .drop(1)
        .onEach {
            ImageEnhancer.cancelAll("realEsrganStyle changed")
            ImageEnhancementCache.clear(appContext)
            onImagePropertyChanged()
        }
        .launchIn(scope)

    merge<Any>(
        readerPreferences.realCuganNoiseLevel().changes().drop(1),
        readerPreferences.realCuganScale().changes().drop(1),
        readerPreferences.realCuganMaxSizeWidth().changes().drop(1),
        readerPreferences.realCuganMaxSizeHeight().changes().drop(1),
        readerPreferences.realCuganSkipMaxSizeWidth().changes().drop(1),
        readerPreferences.realCuganSkipMaxSizeHeight().changes().drop(1),
        readerPreferences.realCuganTileSize().changes().drop(1),
        readerPreferences.realCuganPrecision().changes().drop(1),
        readerPreferences.realCuganFp16Arithmetic().changes().drop(1),
    )
        .onEach { ImageEnhancer.cancelAll("image enhancement setting changed") }
        .debounce(500)
        .onEach {
            ImageEnhancementCache.clear(appContext)
            onImagePropertyChanged()
        }
        .launchIn(scope)

    readerPreferences.realCuganProcessingBackend().changes()
        .drop(1)
        .onEach { ImageEnhancer.cancelAll("realCuganProcessingBackend changed") }
        .debounce(500)
        .onEach { onImagePropertyChanged() }
        .launchIn(scope)

    merge<Any>(
        readerPreferences.inkFilter().changes().drop(1),
        readerPreferences.inkBleedingIntensity().changes().drop(1),
        readerPreferences.inkBumpIntensity().changes().drop(1),
        readerPreferences.inkOriginalIntensity().changes().drop(1),
    )
        .onEach { ImageEnhancer.cancelAll("ink filter changed") }
        .debounce(500)
        .onEach { onImagePropertyChanged() }
        .launchIn(scope)

    readerPreferences.realCuganShowStatus().changes()
        .drop(1)
        .onEach { onImagePropertyChanged() }
        .launchIn(scope)

    readerPreferences.realCuganPreloadSize().changes()
        .drop(1)
        .onEach { onImagePropertyChanged() }
        .launchIn(scope)
}
