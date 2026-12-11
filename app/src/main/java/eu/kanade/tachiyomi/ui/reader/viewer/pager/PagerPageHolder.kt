package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.graphics.createBitmap
import androidx.core.view.isVisible
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.realCuganEnabled
import eu.kanade.tachiyomi.ui.reader.setting.realCuganShowStatus
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.reader.viewer.activeEnhancementLabel
import eu.kanade.tachiyomi.ui.reader.viewer.updateEnhancementStatus
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.util.system.GLUtil
import eu.kanade.tachiyomi.util.waifu2x.ImageEnhancementCache
import eu.kanade.tachiyomi.util.waifu2x.ImageEnhancer
import eu.kanade.tachiyomi.widget.ViewPagerAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.decoder.ImageDecoder
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.InputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * View of the ViewPager that contains a page of a chapter.
 */
@SuppressLint("ViewConstructor")
class PagerPageHolder(
    readerThemedContext: Context,
    val viewer: PagerViewer,
    val page: ReaderPage,
    private var extraPage: ReaderPage? = null,
    // KMK -->
    @ColorInt private val seedColor: Int? = null,
    // KMK <--
) : ReaderPageImageView(readerThemedContext), ViewPagerAdapter.PositionableView {

    /**
     * Item that identifies this view. Needed by the adapter to not recreate views.
     */
    override val item
        get() = page to extraPage

    /**
     * Loading progress bar to indicate the current progress.
     */
    private var progressIndicator: ReaderProgressIndicator? = null // = ReaderProgressIndicator(readerThemedContext)

    /**
     * Error layout to show when the image fails to load.
     */
    private var errorLayout: ReaderErrorBinding? = null

    private val scope = MainScope()

    /**
     * Job for loading the page and processing changes to the page's status.
     */
    private var loadJob: Job? = null

    /**
     * Job for loading the page.
     */
    private var extraLoadJob: Job? = null

    // KMK -->
    private var extraEnhancementWatchJob: Job? = null
    private var extraEnhancementState: String? = null
    private var halfStatusJob: Job? = null
    private var hasReceivedSelection = false
    private val readerPreferences by lazy { Injekt.get<ReaderPreferences>() }
    private val leftStatusView by lazy { createHalfStatusView(Gravity.BOTTOM or Gravity.START) }
    private val rightStatusView by lazy { createHalfStatusView(Gravity.BOTTOM or Gravity.END) }
    // KMK <--

    init {
        // KMK -->
        pageIndex = page.index
        mangaId = viewer.activity.viewModel.manga?.id ?: -1L
        chapterId = page.chapter.chapter.id ?: -1L
        readerPage = page
        suppressDefaultStatus = extraPage != null
        originalImageSourceFactory = { buildOriginalDisplaySource() }
        if (usesEnhancedDisplayTransform()) {
            enhancedImageSourceFactory = { buildEnhancedDisplaySource(it) }
        }
        loadJob = scope.launch { loadPagesAndProcessStatus() }
        // KMK <--
    }

    /**
     * Called when this view is detached from the window. Unsubscribes any active subscription.
     */
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        loadJob?.cancel()
        loadJob = null
        extraLoadJob?.cancel()
        extraLoadJob = null
        // KMK -->
        extraEnhancementWatchJob?.cancel()
        extraEnhancementWatchJob = null
        halfStatusJob?.cancel()
        halfStatusJob = null
        recycle()
        // KMK <--
    }

    private fun initProgressIndicator() {
        if (progressIndicator == null) {
            progressIndicator = ReaderProgressIndicator(
                context = context,
                // KMK -->
                seedColor = seedColor,
                // KMK <--
            )
            addView(progressIndicator)
        }
    }

    // KMK -->
    /**
     * Loads both [page] and optional [extraPage] in parallel and combines their status flows so
     * [setImage] runs once when both pages are ready instead of racing concurrently.
     */
    private suspend fun loadPagesAndProcessStatus() {
        val loader = page.chapter.pageLoader ?: return
        val secondaryPage = extraPage
        supervisorScope {
            launchIO {
                loader.loadPage(page)
            }
            if (secondaryPage != null) {
                extraLoadJob = launchIO {
                    loader.loadPage(secondaryPage)
                }
            }

            if (secondaryPage == null) {
                page.statusFlow.collectLatest { state ->
                    when (state) {
                        Page.State.Queue -> setQueued()
                        Page.State.LoadPage -> setLoading()
                        Page.State.DownloadImage -> {
                            setDownloading()
                            page.progressFlow.collectLatest { value ->
                                progressIndicator?.setProgress(value)
                            }
                        }
                        Page.State.Ready -> setImage()
                        is Page.State.Error -> setError(state.error)
                    }
                }
            } else {
                combine(page.statusFlow, secondaryPage.statusFlow) { s1, s2 -> s1 to s2 }
                    .collectLatest { (s1, s2) ->
                        when {
                            s1 is Page.State.Error -> setError(s1.error)
                            s2 is Page.State.Error -> setError(s2.error)
                            s1 == Page.State.DownloadImage || s2 == Page.State.DownloadImage -> {
                                setDownloading()
                                combine(page.progressFlow, secondaryPage.progressFlow) { p1, p2 ->
                                    (p1 + p2) / 2
                                }.collectLatest { value ->
                                    progressIndicator?.setProgress(value)
                                }
                            }
                            s1 == Page.State.Queue || s2 == Page.State.Queue -> setQueued()
                            s1 == Page.State.LoadPage || s2 == Page.State.LoadPage -> setLoading()
                            s1 == Page.State.Ready && s2 == Page.State.Ready -> setImage()
                        }
                    }
            }
        }
    }
    // KMK <--

    /**
     * Called when the page is queued.
     */
    private fun setQueued() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is loading.
     */
    private fun setLoading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is downloading.
     */
    private fun setDownloading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is ready.
     */
    private suspend fun setImage() {
        if (extraPage == null) {
            progressIndicator?.setProgress(0)
        } else {
            progressIndicator?.setProgress(95)
        }

        val streamFn = page.stream ?: return
        val streamFn2 = extraPage?.stream

        try {
            // KMK -->
            var displayedPrimaryEnhancedFile: File? = null
            var displayedSecondaryEnhancedFile: File? = null
            // KMK <--
            val (source, isAnimated, background) = withIOContext {
                // KMK -->
                val enhanceEnabled = readerPreferences.realCuganEnabled().get()
                val primaryCachedFile = if (enhanceEnabled) currentEnhancedFile(page) else null
                val primaryCachedBuf = primaryCachedFile?.let(ImageEnhancementCache::readCachedImage)
                if (primaryCachedBuf != null) {
                    displayedPrimaryEnhancedFile = primaryCachedFile
                }
                val primaryStream = primaryCachedBuf?.inputStream() ?: streamFn()
                primaryStream.buffered(16).use { source ->
                    // KMK <--
                    // SY -->
                    if (extraPage != null) {
                        // KMK -->
                        val secondaryPage = extraPage!!
                        val secondaryCachedFile = if (enhanceEnabled) currentEnhancedFile(secondaryPage) else null
                        val secondaryCachedBuf = secondaryCachedFile?.let(ImageEnhancementCache::readCachedImage)
                        if (secondaryCachedBuf != null) {
                            displayedSecondaryEnhancedFile = secondaryCachedFile
                        }
                        val secondaryStream = secondaryCachedBuf?.inputStream() ?: streamFn2?.invoke()
                        secondaryStream?.buffered(16)
                        // KMK <--
                    } else {
                        null
                    }.use { source2 ->
                        val itemSource = if (viewer.config.dualPageSplit) {
                            process(item.first, Buffer().readFrom(source))
                        } else {
                            mergePages(Buffer().readFrom(source), source2?.let { Buffer().readFrom(it) })
                        }
                        // SY <--
                        val isAnimated = ImageUtil.isAnimatedAndSupported(itemSource)
                        val background = if (!isAnimated && viewer.config.automaticBackground) {
                            ImageUtil.chooseBackground(context, itemSource.peek())
                        } else {
                            null
                        }
                        Triple(itemSource, isAnimated, background)
                    }
                }
            }
            withUIContext {
                setImage(
                    source,
                    isAnimated,
                    Config(
                        zoomDuration = viewer.config.doubleTapAnimDuration,
                        minimumScaleType = viewer.config.imageScaleType,
                        // KMK -->
                        cropBorders = viewer.config.imageCropBorders && extraPage == null,
                        // KMK <--
                        zoomStartPosition = viewer.config.imageZoomType,
                        landscapeZoom = viewer.config.landscapeZoom,
                        // KMK -->
                        disableZoomIn = viewer.config.disableZoomIn,
                        doubleTapZoom = viewer.config.doubleTapZoom,
                        landscapeZoomScaleType = viewer.config.landscapeZoomScaleType,
                        // KMK <--
                    ),
                    // KMK -->
                    streamFn.takeUnless { usesEnhancedDisplayTransform() },
                    // KMK <--
                )
                if (!isAnimated) {
                    pageBackground = background
                }
                removeErrorLayout()
                // KMK -->
                markInitialEnhancedFile(displayedPrimaryEnhancedFile)
                setTransitionTargetPage(page)
                startExtraEnhancementWatcherIfNeeded(
                    initialState = if (displayedSecondaryEnhancedFile != null) "cached" else "raw",
                )
                startHalfStatusWatcherIfNeeded()
                extraPage?.let { secondary ->
                    if (secondary.status == Page.State.Ready &&
                        ImageEnhancer.isFocusedTarget(secondary.index, secondary.enhancementKeySuffix)
                    ) {
                        ensureVisibleExtraPageEnhancement()
                    }
                }
                // KMK <--
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            withUIContext {
                setError(e)
            }
        }
    }

    private fun process(page: ReaderPage, imageSource: BufferedSource): BufferedSource {
        if (viewer.config.dualPageRotateToFit) {
            return rotateDualPage(imageSource)
        }

        if (!viewer.config.dualPageSplit) {
            return imageSource
        }

        if (page is InsertPage) {
            return splitInHalf(imageSource)
        }

        val isDoublePage = ImageUtil.isWideImage(imageSource)
        if (!isDoublePage) {
            return imageSource
        }

        onPageSplit(page)

        return splitInHalf(imageSource)
    }

    private fun rotateDualPage(imageSource: BufferedSource): BufferedSource {
        val isDoublePage = ImageUtil.isWideImage(imageSource)
        return if (isDoublePage) {
            val rotation = if (viewer.config.dualPageRotateToFitInvert) -90f else 90f
            ImageUtil.rotateImage(imageSource, rotation)
        } else {
            imageSource
        }
    }

    private fun mergePages(imageSource: BufferedSource, imageSource2: BufferedSource?): BufferedSource {
        // Handle adding a center margin to wide images if requested
        if (imageSource2 == null) {
            return handleWideImage(imageSource)
        }

        if (page.fullPage) return imageSource
        if (ImageUtil.isAnimatedAndSupported(imageSource)) {
            page.fullPage = true
            splitDoublePages()
            return imageSource
        } else if (ImageUtil.isAnimatedAndSupported(imageSource2)) {
            page.isolatedPage = true
            extraPage?.fullPage = true
            splitDoublePages()
            return imageSource
        }

        val imageBitmap = decodeImage(imageSource)
        if (imageBitmap == null) {
            imageSource2.close()
            page.fullPage = true
            splitDoublePages()
            logcat(LogPriority.ERROR) { "Cannot combine pages" }
            return imageSource
        }

        scope.launch { progressIndicator?.setProgress(96) }
        if (imageBitmap.height < imageBitmap.width) {
            // KMK -->
            imageBitmap.recycle()
            // KMK <--
            imageSource2.close()
            page.fullPage = true
            splitDoublePages()
            return imageSource
        }

        val imageBitmap2 = decodeImage(imageSource2)
        if (imageBitmap2 == null) {
            // KMK -->
            imageBitmap.recycle()
            // KMK <--
            imageSource2.close()
            extraPage?.fullPage = true
            page.isolatedPage = true
            splitDoublePages()
            logcat(LogPriority.ERROR) { "Cannot combine pages" }
            return imageSource
        }

        scope.launch { progressIndicator?.setProgress(97) }
        if (imageBitmap2.height < imageBitmap2.width) {
            // KMK -->
            imageBitmap.recycle()
            imageBitmap2.recycle()
            // KMK <--
            imageSource2.close()
            extraPage?.fullPage = true
            page.isolatedPage = true
            splitDoublePages()
            return imageSource
        }

        val isLTR = (viewer !is R2LPagerViewer) xor viewer.config.invertDoublePages
        val centerMargin = calculateCenterMargin(imageBitmap.height, imageBitmap2.height)

        imageSource.close()
        imageSource2.close()

        // KMK -->
        return try {
            if (
                readerPreferences.realCuganEnabled().get() ||
                viewer.config.imageCropBorders ||
                imageBitmap.height != imageBitmap2.height
            ) {
                mergeNormalizedBitmaps(imageBitmap, imageBitmap2, isLTR, centerMargin, viewer.config.pageCanvasColor)
            } else {
                ImageUtil.mergeBitmaps(imageBitmap, imageBitmap2, isLTR, centerMargin, viewer.config.pageCanvasColor) {
                    updateProgress(it)
                }
            }
        } finally {
            if (!imageBitmap.isRecycled) imageBitmap.recycle()
            if (!imageBitmap2.isRecycled) imageBitmap2.recycle()
        }
        // KMK <--
    }

    private fun handleWideImage(imageSource: BufferedSource): BufferedSource {
        return if (
            !ImageUtil.isAnimatedAndSupported(imageSource) &&
            ImageUtil.isWideImage(imageSource) &&
            viewer.config.centerMarginType and PagerConfig.CenterMarginType.WIDE_PAGE_CENTER_MARGIN > 0 &&
            !viewer.config.imageCropBorders
        ) {
            ImageUtil.addHorizontalCenterMargin(imageSource, height, context)
        } else {
            imageSource
        }
    }

    private fun decodeImage(imageSource: BufferedSource): Bitmap? {
        return try {
            // KMK -->
            val decoder = ImageDecoder.newInstance(imageSource.peek().inputStream()) ?: return null
            try {
                decoder.decode()
            } finally {
                decoder.recycle()
            }
            // KMK <--
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Cannot decode image" }
            null
        }
    }

    private fun calculateCenterMargin(height: Int, height2: Int): Int {
        return if (viewer.config.centerMarginType and PagerConfig.CenterMarginType.DOUBLE_PAGE_CENTER_MARGIN > 0 &&
            !viewer.config.imageCropBorders
        ) {
            96 / (this.height.coerceAtLeast(1) / max(height, height2).coerceAtLeast(1)).coerceAtLeast(1)
        } else {
            0
        }
    }

    private fun updateProgress(progress: Int) {
        scope.launch {
            if (progress == 100) {
                progressIndicator?.hide()
            } else {
                progressIndicator?.setProgress(progress)
            }
        }
    }

    private fun splitDoublePages() {
        scope.launch {
            delay(100)
            viewer.splitDoublePages(page)
            if (extraPage?.fullPage == true || page.fullPage) {
                extraPage = null
            }
        }
    }

    private fun splitInHalf(imageSource: BufferedSource): BufferedSource {
        var side = when {
            viewer is L2RPagerViewer && page is InsertPage -> ImageUtil.Side.RIGHT
            viewer !is L2RPagerViewer && page is InsertPage -> ImageUtil.Side.LEFT
            viewer is L2RPagerViewer && page !is InsertPage -> ImageUtil.Side.LEFT
            viewer !is L2RPagerViewer && page !is InsertPage -> ImageUtil.Side.RIGHT
            else -> error("We should choose a side!")
        }

        if (viewer.config.dualPageInvert) {
            side = when (side) {
                ImageUtil.Side.RIGHT -> ImageUtil.Side.LEFT
                ImageUtil.Side.LEFT -> ImageUtil.Side.RIGHT
            }
        }

        val sideMargin = if ((viewer.config.centerMarginType and PagerConfig.CenterMarginType.DOUBLE_PAGE_CENTER_MARGIN) >
            0 &&
            viewer.config.doublePages &&
            !viewer.config.imageCropBorders
        ) {
            48
        } else {
            0
        }

        return ImageUtil.splitInHalf(imageSource, side, sideMargin)
    }

    private fun onPageSplit(page: ReaderPage) {
        val newPage = InsertPage(page)
        viewer.onPageSplit(page, newPage)
    }

    /**
     * Called when the page has an error.
     */
    private fun setError(error: Throwable?) {
        progressIndicator?.hide()
        showErrorLayout(error)
    }

    override fun onImageLoaded() {
        // KMK -->
        if (!hasReceivedSelection && viewer.isSelectedHolder(this)) {
            onPageSelected(forward = true)
        }
        // KMK <--
        super.onImageLoaded()
        progressIndicator?.hide()
    }

    // KMK -->
    override fun getSecondaryPageIndex(): Int? = extraPage?.index

    override fun getSecondaryPageVariant(): String = extraPage?.enhancementKeySuffix.orEmpty()

    override fun onPageSelected(forward: Boolean) {
        hasReceivedSelection = true
        setTransitionTargetPage(page)
        super.onPageSelected(forward)
        ensureVisibleExtraPageEnhancement()
    }
    // KMK <--

    /**
     * Called when an image fails to decode.
     */
    override fun onImageLoadError(error: Throwable?) {
        // KMK -->
        if (recoverEnhancedCacheLoad(error)) return
        // KMK <--
        super.onImageLoadError(error)
        setError(error)
    }

    /**
     * Called when an image is zoomed in/out.
     */
    override fun onScaleChanged(newScale: Float) {
        super.onScaleChanged(newScale)
        viewer.activity.hideMenu()
    }

    private fun showErrorLayout(error: Throwable?): ReaderErrorBinding {
        if (errorLayout == null) {
            errorLayout = ReaderErrorBinding.inflate(LayoutInflater.from(context), this, true)
            errorLayout?.actionRetry?.viewer = viewer
            errorLayout?.actionRetry?.setOnClickListener {
                page.chapter.pageLoader?.retryPage(page)
            }
        }

        val imageUrl = page.imageUrl
        errorLayout?.actionOpenInWebView?.isVisible = imageUrl != null
        if (imageUrl != null) {
            if (imageUrl.startsWith("http", true)) {
                errorLayout?.actionOpenInWebView?.viewer = viewer
                errorLayout?.actionOpenInWebView?.setOnClickListener {
                    val sourceId = viewer.activity.viewModel.manga?.source

                    val intent = WebViewActivity.newIntent(context, imageUrl, sourceId)
                    context.startActivity(intent)
                }
            }
        }

        errorLayout?.errorMessage?.text = with(context) { error?.formattedMessage }
            ?: context.stringResource(MR.strings.decode_image_error)

        errorLayout?.root?.isVisible = true
        return errorLayout!!
    }

    /**
     * Removes the decode error layout from the holder, if found.
     */
    private fun removeErrorLayout() {
        errorLayout?.root?.isVisible = false
        errorLayout = null
    }

    // KMK -->
    private fun createHalfStatusView(gravity: Int): TextView {
        return TextView(context).apply {
            layoutParams = LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                this.gravity = gravity
                setMargins(20, 0, 20, 20)
            }
            setTextColor(Color.WHITE)
            setShadowLayer(5f, 0f, 0f, Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, 0, 0)
            isVisible = false
            this@PagerPageHolder.addEnhancementStatusView(this)
        }
    }

    private fun usesEnhancedDisplayTransform(): Boolean {
        return extraPage != null || viewer.config.dualPageSplit || viewer.config.dualPageRotateToFit
    }

    private fun currentEnhancedFile(targetPage: ReaderPage): File? {
        if (!readerPreferences.realCuganEnabled().get()) return null
        val key = enhancementCacheKey(targetPage) ?: return null
        ImageEnhancementCache.init(context)
        return ImageEnhancementCache.getCachedImage(
            key.mangaId,
            key.chapterId,
            key.pageIndex,
            key.configHash,
            key.pageVariant,
        )
    }

    private fun enhancementCacheKey(targetPage: ReaderPage): ImageEnhancementCache.CacheKey? {
        val mId = viewer.activity.viewModel.manga?.id ?: return null
        val cId = targetPage.chapter.chapter.id ?: return null
        return ImageEnhancementCache.CacheKey(
            mangaId = mId,
            chapterId = cId,
            pageIndex = targetPage.index,
            configHash = ImageEnhancementCache.getConfigHash(readerPreferences),
            pageVariant = targetPage.enhancementKeySuffix,
        )
    }

    private fun currentDisplayStream(targetPage: ReaderPage): InputStream? {
        val enhancedFile = currentEnhancedFile(targetPage)
        return try {
            if (enhancedFile != null) {
                ImageEnhancementCache.readCachedImage(enhancedFile)?.inputStream() ?: targetPage.stream?.invoke()
            } else {
                targetPage.stream?.invoke()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            targetPage.stream?.invoke()
        }
    }

    private fun buildEnhancedDisplaySource(primaryEnhancedFile: File): BufferedSource? {
        val primaryStream = ImageEnhancementCache.readCachedImage(primaryEnhancedFile)?.inputStream() ?: return null
        return primaryStream.use { s1 ->
            val primaryBuf = Buffer().readFrom(s1)
            val secondary = extraPage
            if (secondary != null) {
                val extraStream = currentDisplayStream(secondary) ?: return null
                extraStream.use { s2 ->
                    mergePages(primaryBuf, Buffer().readFrom(s2))
                }
            } else if (viewer.config.dualPageSplit) {
                process(item.first, primaryBuf)
            } else {
                mergePages(primaryBuf, null)
            }
        }
    }

    private fun buildOriginalDisplaySource(): BufferedSource? {
        val primaryStream = page.stream?.invoke() ?: return null
        return primaryStream.use { primary ->
            val primaryBuf = Buffer().readFrom(primary)
            val secondary = extraPage
            if (secondary != null) {
                val secondaryStream = secondary.stream?.invoke() ?: return null
                secondaryStream.use { s2 -> mergePages(primaryBuf, Buffer().readFrom(s2)) }
            } else if (viewer.config.dualPageSplit) {
                process(item.first, primaryBuf)
            } else {
                mergePages(primaryBuf, null)
            }
        }
    }

    private fun setTransitionTargetPage(targetPage: ReaderPage?) {
        if (extraPage == null || targetPage == null) {
            processedTransitionStartFraction = 0f
            processedTransitionEndFraction = 1f
            return
        }
        val isLTR = (viewer !is R2LPagerViewer) xor viewer.config.invertDoublePages
        val leftPage = if (isLTR) page else extraPage
        if (targetPage == leftPage) {
            processedTransitionStartFraction = 0f
            processedTransitionEndFraction = 0.5f
        } else {
            processedTransitionStartFraction = 0.5f
            processedTransitionEndFraction = 1f
        }
    }

    private fun currentEnhancementState(targetPage: ReaderPage): String {
        if (!readerPreferences.realCuganEnabled().get()) return "disabled"
        val key = enhancementCacheKey(targetPage) ?: return "missing-key"
        ImageEnhancementCache.init(context)
        return when {
            ImageEnhancementCache.isSkipped(key.mangaId, key.chapterId, key.pageIndex, key.configHash, key.pageVariant) -> "skipped"
            ImageEnhancementCache.isCached(key.mangaId, key.chapterId, key.pageIndex, key.configHash, key.pageVariant) -> "cached"
            else -> "raw"
        }
    }

    private fun cacheStateAfterEvent(event: ImageEnhancementCache.CacheEvent): String {
        return when (event) {
            is ImageEnhancementCache.CacheEvent.Saved -> "cached"
            is ImageEnhancementCache.CacheEvent.Skipped -> "skipped"
            is ImageEnhancementCache.CacheEvent.Removed,
            ImageEnhancementCache.CacheEvent.Cleared,
            -> "raw"
        }
    }

    private suspend fun smoothRefreshCombinedDisplay() {
        val secondaryPage = extraPage ?: return
        val rendered = withIOContext {
            val primaryEnhancedFile = currentEnhancedFile(page)
            val secondaryEnhancedFile = currentEnhancedFile(secondaryPage)
            val anchorFile = primaryEnhancedFile ?: secondaryEnhancedFile ?: return@withIOContext null
            val transformedSource = if (primaryEnhancedFile != null) {
                buildEnhancedDisplaySource(primaryEnhancedFile)
            } else {
                val primaryStream = currentDisplayStream(page) ?: return@withIOContext null
                primaryStream.use { s1 ->
                    val extraStream = currentDisplayStream(secondaryPage) ?: return@withIOContext null
                    extraStream.use { s2 ->
                        mergePages(Buffer().readFrom(s1), Buffer().readFrom(s2))
                    }
                }
            } ?: return@withIOContext null
            anchorFile to transformedSource
        } ?: return
        withUIContext {
            setTransitionTargetPage(secondaryPage)
            try {
                setProcessedSource(rendered.first, transformedSource = rendered.second, forceRefresh = true)
            } finally {
                setTransitionTargetPage(page)
            }
        }
    }

    private fun mergeNormalizedBitmaps(
        first: Bitmap,
        second: Bitmap,
        isLTR: Boolean,
        centerMargin: Int,
        @ColorInt background: Int,
    ): BufferedSource {
        val firstRect = contentRect(first)
        val secondRect = contentRect(second)
        val firstW = firstRect.width().coerceAtLeast(1)
        val firstH = firstRect.height().coerceAtLeast(1)
        val secondW = secondRect.width().coerceAtLeast(1)
        val secondH = secondRect.height().coerceAtLeast(1)

        val maxHeight = max(firstH, secondH).coerceAtLeast(1)
        val scaledFirstW = (firstW.toDouble() * maxHeight / firstH)
            .roundToInt()
            .coerceAtLeast(1)
        val scaledSecondW = (secondW.toDouble() * maxHeight / secondH)
            .roundToInt()
            .coerceAtLeast(1)
        val rawTotalW = scaledFirstW + scaledSecondW + centerMargin

        val maxDim = GLUtil.DEVICE_TEXTURE_LIMIT.coerceAtMost(8192)
        val dimScale = min(1.0, min(maxDim.toDouble() / rawTotalW, maxDim.toDouble() / maxHeight))
        val maxPixels = 28_000_000.0
        val pixelScale = if (rawTotalW.toDouble() * maxHeight * dimScale * dimScale > maxPixels) {
            sqrt(maxPixels / (rawTotalW.toDouble() * maxHeight))
        } else {
            dimScale
        }
        val finalScale = min(dimScale, pixelScale)

        val outHeight = (maxHeight * finalScale).roundToInt().coerceAtLeast(1)
        val outFirstW = (scaledFirstW * finalScale).roundToInt().coerceAtLeast(1)
        val outSecondW = (scaledSecondW * finalScale).roundToInt().coerceAtLeast(1)
        val outMargin = (centerMargin * finalScale).roundToInt().coerceAtLeast(0)
        val outTotalW = outFirstW + outSecondW + outMargin

        val result = createBitmap(outTotalW, outHeight)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply {
            isFilterBitmap = true
            isDither = true
        }
        return try {
            val canvas = Canvas(result)
            canvas.drawColor(background)
            val firstLeft = if (isLTR) 0 else outSecondW + outMargin
            val secondLeft = if (isLTR) outFirstW + outMargin else 0
            canvas.drawBitmap(first, firstRect, Rect(firstLeft, 0, firstLeft + outFirstW, outHeight), paint)
            updateProgress(98)
            canvas.drawBitmap(second, secondRect, Rect(secondLeft, 0, secondLeft + outSecondW, outHeight), paint)
            updateProgress(99)

            val output = Buffer()
            result.compress(Bitmap.CompressFormat.JPEG, 95, output.outputStream())
            updateProgress(100)
            output
        } finally {
            result.recycle()
        }
    }

    private fun contentRect(bitmap: Bitmap): Rect {
        if (!viewer.config.imageCropBorders || bitmap.width <= 4 || bitmap.height <= 4) {
            return Rect(0, 0, bitmap.width, bitmap.height)
        }
        val detected = detectContentRect(bitmap)
        // Guard against cropping away blank/minimalist pages
        return if (detected.width() < bitmap.width / 5 || detected.height() < bitmap.height / 5) {
            Rect(0, 0, bitmap.width, bitmap.height)
        } else {
            detected
        }
    }

    private fun detectContentRect(bitmap: Bitmap): Rect {
        val width = bitmap.width
        val height = bitmap.height

        fun colorsAreSimilar(first: Int, second: Int, tolerance: Int = 24): Boolean {
            return kotlin.math.abs(Color.red(first) - Color.red(second)) <= tolerance &&
                kotlin.math.abs(Color.green(first) - Color.green(second)) <= tolerance &&
                kotlin.math.abs(Color.blue(first) - Color.blue(second)) <= tolerance
        }

        val corners = listOf(
            bitmap.getPixel(0, 0),
            bitmap.getPixel(width - 1, 0),
            bitmap.getPixel(0, height - 1),
            bitmap.getPixel(width - 1, height - 1),
        )
        val backgroundColor = corners.maxByOrNull { candidate ->
            corners.count { colorsAreSimilar(candidate, it) }
        } ?: corners.first()

        val sampleStepY = max(1, height / 160)
        val sampleStepX = max(1, width / 160)
        val maxColumnMismatches = max(2, ((height / sampleStepY) * 0.08f).toInt())
        val maxRowMismatches = max(2, ((width / sampleStepX) * 0.08f).toInt())

        fun isBackgroundColumn(x: Int): Boolean {
            var mismatches = 0
            for (y in 0 until height step sampleStepY) {
                if (!colorsAreSimilar(bitmap.getPixel(x, y), backgroundColor)) {
                    mismatches++
                    if (mismatches > maxColumnMismatches) return false
                }
            }
            return true
        }

        fun isBackgroundRow(y: Int): Boolean {
            var mismatches = 0
            for (x in 0 until width step sampleStepX) {
                if (!colorsAreSimilar(bitmap.getPixel(x, y), backgroundColor)) {
                    mismatches++
                    if (mismatches > maxRowMismatches) return false
                }
            }
            return true
        }

        var left = 0
        while (left < width - 1 && isBackgroundColumn(left)) left++
        var right = width - 1
        while (right > left && isBackgroundColumn(right)) right--
        var top = 0
        while (top < height - 1 && isBackgroundRow(top)) top++
        var bottom = height - 1
        while (bottom > top && isBackgroundRow(bottom)) bottom--

        return Rect(left, top, right + 1, bottom + 1)
    }

    private fun startExtraEnhancementWatcherIfNeeded(initialState: String? = null) {
        val targetPage = extraPage ?: return
        if (!readerPreferences.realCuganEnabled().get()) return
        if (extraEnhancementWatchJob?.isActive == true) {
            if (initialState != null) extraEnhancementState = initialState
            return
        }

        extraEnhancementWatchJob?.cancel()
        extraEnhancementWatchJob = scope.launch {
            val key = enhancementCacheKey(targetPage) ?: return@launch
            extraEnhancementState = initialState ?: withIOContext { currentEnhancementState(targetPage) }
            // Catch a cache write that completed between initial render and watcher startup
            if (extraEnhancementState != "cached" && withIOContext { currentEnhancementState(targetPage) } == "cached") {
                extraEnhancementState = "cached"
                if (page.status == Page.State.Ready && targetPage.status == Page.State.Ready) {
                    runCatching { smoothRefreshCombinedDisplay() }
                }
            }
            ImageEnhancementCache.events.collect { event ->
                if (!event.affects(key.mangaId, key.chapterId, key.pageIndex, key.configHash, key.pageVariant)) {
                    return@collect
                }
                val newState = cacheStateAfterEvent(event)
                if (newState != extraEnhancementState) {
                    val previousState = extraEnhancementState
                    extraEnhancementState = newState
                    if (
                        newState == "cached" &&
                        previousState != "cached" &&
                        page.status == Page.State.Ready &&
                        targetPage.status == Page.State.Ready
                    ) {
                        try {
                            smoothRefreshCombinedDisplay()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logcat(LogPriority.WARN, e) { "PagerPageHolder: Keeping current spread after enhancement refresh failed" }
                        } catch (e: OutOfMemoryError) {
                            logcat(LogPriority.ERROR, e) { "PagerPageHolder: Not enough memory to refresh enhanced spread" }
                        }
                    }
                }
            }
        }
    }

    private fun startHalfStatusWatcherIfNeeded() {
        if (extraPage == null) {
            leftStatusView.isVisible = false
            rightStatusView.isVisible = false
            halfStatusJob?.cancel()
            halfStatusJob = null
            return
        }

        suppressDefaultStatus = true
        halfStatusJob?.cancel()
        halfStatusJob = scope.launch {
            val isLTR = (viewer !is R2LPagerViewer) xor viewer.config.invertDoublePages
            val leftPage = if (isLTR) page else extraPage
            val rightPage = if (isLTR) extraPage else page
            val leftKey = leftPage?.let(::enhancementCacheKey)
            val rightKey = rightPage?.let(::enhancementCacheKey)
            var leftState = leftPage?.let { withIOContext { currentEnhancementState(it) } }
            var rightState = rightPage?.let { withIOContext { currentEnhancementState(it) } }

            launch {
                ImageEnhancementCache.events.collect { event ->
                    if (leftKey != null &&
                        event.affects(leftKey.mangaId, leftKey.chapterId, leftKey.pageIndex, leftKey.configHash, leftKey.pageVariant)
                    ) {
                        leftState = cacheStateAfterEvent(event)
                    }
                    if (rightKey != null &&
                        event.affects(rightKey.mangaId, rightKey.chapterId, rightKey.pageIndex, rightKey.configHash, rightKey.pageVariant)
                    ) {
                        rightState = cacheStateAfterEvent(event)
                    }
                }
            }

            while (isActive) {
                if (!readerPreferences.realCuganEnabled().get() || !readerPreferences.realCuganShowStatus().get()) {
                    leftStatusView.isVisible = false
                    rightStatusView.isVisible = false
                } else {
                    if (leftState != "cached" && leftKey != null &&
                        !ImageEnhancer.hasRequest(leftKey.mangaId, leftKey.chapterId, leftKey.pageIndex, leftKey.pageVariant)
                    ) {
                        leftState = leftPage?.let { withIOContext { currentEnhancementState(it) } }
                    }
                    if (rightState != "cached" && rightKey != null &&
                        !ImageEnhancer.hasRequest(rightKey.mangaId, rightKey.chapterId, rightKey.pageIndex, rightKey.pageVariant)
                    ) {
                        rightState = rightPage?.let { withIOContext { currentEnhancementState(it) } }
                    }
                    leftStatusView.updateEnhancementStatus(enhancementStatusLabel(leftPage, leftState))
                    rightStatusView.updateEnhancementStatus(enhancementStatusLabel(rightPage, rightState))
                }
                delay(500)
            }
        }
    }

    private fun enhancementStatusLabel(targetPage: ReaderPage?, cacheState: String?): String? {
        targetPage ?: return null
        if (!readerPreferences.realCuganEnabled().get()) return null
        val mId = viewer.activity.viewModel.manga?.id ?: return null
        val cId = targetPage.chapter.chapter.id ?: return null
        val variant = targetPage.enhancementKeySuffix
        return when {
            cacheState == "cached" -> context.getString(R.string.reader_status_processed)
            cacheState == "skipped" -> context.getString(R.string.reader_status_raw)
            ImageEnhancer.isActivelyProcessing(mId, cId, targetPage.index, variant) ->
                context.activeEnhancementLabel(mId, cId, targetPage.index, variant)
            ImageEnhancer.hasRequest(mId, cId, targetPage.index, variant) ->
                context.getString(R.string.reader_status_queued)
            else -> context.getString(R.string.reader_status_raw)
        }
    }

    private fun ensureVisibleExtraPageEnhancement() {
        val targetPage = extraPage ?: return
        if (!readerPreferences.realCuganEnabled().get()) return
        val mId = viewer.activity.viewModel.manga?.id ?: return
        val cId = targetPage.chapter.chapter.id ?: return
        val originalStream = targetPage.stream ?: return

        ImageEnhancementCache.init(context)
        val configHash = ImageEnhancementCache.getConfigHash(readerPreferences)
        val variant = targetPage.enhancementKeySuffix
        if (ImageEnhancementCache.isCached(mId, cId, targetPage.index, configHash, variant)) return
        if (ImageEnhancementCache.isSkipped(mId, cId, targetPage.index, configHash, variant)) {
            ImageEnhancementCache.removeSkipMarker(mId, cId, targetPage.index, configHash, variant)
        }

        ImageEnhancer.enhanceLazy(
            context = context.applicationContext,
            mangaId = mId,
            chapterId = cId,
            pageIndex = targetPage.index,
            highPriority = true,
            pageVariant = variant,
        ) {
            try {
                originalStream().use { Buffer().readFrom(it) }
            } catch (_: Exception) {
                targetPage.imageUrl
            }
        }
    }
    // KMK <--
}
