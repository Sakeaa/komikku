package eu.kanade.tachiyomi.ui.reader.viewer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.annotation.CallSuper
import androidx.annotation.StyleRes
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.animation.doOnEnd
import androidx.core.os.postDelayed
import androidx.core.view.isVisible
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import coil3.BitmapImage
import coil3.asDrawable
import coil3.dispose
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.size.Precision
import coil3.size.ViewSizeResolver
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.EASE_IN_OUT_QUAD
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.EASE_OUT_QUAD
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.SCALE_TYPE_CENTER_INSIDE
import com.github.chrisbanes.photoview.PhotoView
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.coil.cropBorders
import eu.kanade.tachiyomi.data.coil.customDecoder
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences.LandscapeZoomScaleType
import eu.kanade.tachiyomi.ui.reader.setting.realCuganEnabled
import eu.kanade.tachiyomi.ui.reader.setting.realCuganPreloadSize
import eu.kanade.tachiyomi.ui.reader.setting.realCuganShowStatus
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonSubsamplingImageView
import eu.kanade.tachiyomi.util.system.animatorDurationScale
import eu.kanade.tachiyomi.util.view.isVisibleOnScreen
import eu.kanade.tachiyomi.util.waifu2x.ImageEnhancementCache
import eu.kanade.tachiyomi.util.waifu2x.ImageEnhancer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * A wrapper view for showing page image.
 *
 * Animated image will be drawn by [PhotoView] while [SubsamplingScaleImageView] will take non-animated image.
 *
 * @param isWebtoon if true, [WebtoonSubsamplingImageView] will be used instead of [SubsamplingScaleImageView]
 * and [AppCompatImageView] will be used instead of [PhotoView]
 */
open class ReaderPageImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    @AttrRes defStyleAttrs: Int = 0,
    @StyleRes defStyleRes: Int = 0,
    private val isWebtoon: Boolean = false,
) : FrameLayout(context, attrs, defStyleAttrs, defStyleRes) {

    private val alwaysDecodeLongStripWithSSIV by lazy {
        Injekt.get<BasePreferences>().alwaysDecodeLongStripWithSSIV.get()
    }

    private var pageView: View? = null

    private var config: Config? = null

    // KMK -->
    private val viewScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val readerPreferences: ReaderPreferences by injectLazy()
    private val enhancementStatusViews = mutableListOf<View>()

    private val realCuganEnabled: Boolean
        get() = readerPreferences.realCuganEnabled().get()

    private val preloadSize: Int
        get() = if (realCuganEnabled) readerPreferences.realCuganPreloadSize().get() else 4

    private val realCuganShowStatus: Boolean
        get() = readerPreferences.realCuganShowStatus().get()

    private var isSettingProcessedImage = false
    private var currentLoadedUri: String? = null
    private var imageRevision = 0
    private var hasDisplayedImage = false
    private var pendingInitialEnhancement: (() -> Unit)? = null
    private var currentCachedFile: File? = null
    private var originalStreamFn: (() -> InputStream)? = null
    private var enhancedRecoveryCount = 0
    private val statusUpdateVersion = AtomicInteger()

    var enhancedImageSourceFactory: ((File) -> BufferedSource?)? = null
    var originalImageSourceFactory: (() -> BufferedSource?)? = null
    var suppressDefaultStatus = false

    private var processingJob: Job? = null
    private var processingKey: EnhancementPollKey? = null
    private var enhancedBitmap: Bitmap? = null
    private var processedSwapView: SubsamplingScaleImageView? = null
    private var outgoingProcessedView: SubsamplingScaleImageView? = null
    private var processedSwapAnimator: ValueAnimator? = null

    private data class EnhancementPollKey(
        val revision: Int,
        val mangaId: Long,
        val chapterId: Long,
        val pageIndex: Int,
        val pageVariant: String,
        val configHash: String,
    )

    var pageIndex: Int = -1
    var mangaId: Long = -1L
    var chapterId: Long = -1L
    var readerPage: ReaderPage? = null
    var enhancementVariantOverride: String? = null
    var enhancementStreamOverride: (() -> InputStream)? = null
    var processedTransitionStartFraction: Float = 0f
    var processedTransitionEndFraction: Float = 1f
    var controlsCurrentPageSelection: Boolean = true

    protected fun addEnhancementStatusView(view: View) {
        enhancementStatusViews += view
        addView(view)
    }

    protected fun bringEnhancementStatusToFront() {
        enhancementStatusViews.forEach { it.bringToFront() }
    }

    private val statusView: TextView by lazy {
        TextView(context).apply {
            layoutParams = LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                setMargins(20, 0, 0, 20)
            }
            setTextColor(Color.WHITE)
            setShadowLayer(5f, 0f, 0f, Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, 0, 0)
            isVisible = false
            this@ReaderPageImageView.addEnhancementStatusView(this)
        }
    }

    private val enhancedOverlay: AppCompatImageView by lazy {
        AppCompatImageView(context).apply {
            layoutParams = LayoutParams(MATCH_PARENT, MATCH_PARENT)
            scaleType = ImageView.ScaleType.FIT_CENTER
            isVisible = false
            this@ReaderPageImageView.addView(this)
        }
    }

    private fun updateStatus(text: String?) {
        val version = statusUpdateVersion.incrementAndGet()
        val revision = imageRevision
        val applyStatus = Runnable {
            if (version == statusUpdateVersion.get() && revision == imageRevision) {
                statusView.updateEnhancementStatus(text.takeIf { !suppressDefaultStatus && realCuganShowStatus })
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) applyStatus.run() else post(applyStatus)
    }
    // KMK <--

    var onImageLoaded: (() -> Unit)? = null
    var onImageLoadError: ((Throwable?) -> Unit)? = null
    var onScaleChanged: ((newScale: Float) -> Unit)? = null
    var onViewClicked: (() -> Unit)? = null

    /**
     * For automatic background. Will be set as background color when [onImageLoaded] is called.
     */
    var pageBackground: Drawable? = null

    @CallSuper
    open fun onImageLoaded() {
        // KMK -->
        hasDisplayedImage = true
        // KMK <--
        onImageLoaded?.invoke()
        background = pageBackground
        // KMK -->
        notifyVisibleImageDisplayed()
        if (isSettingProcessedImage) {
            pageView?.alpha = 1f
            enhancedOverlay.animate().cancel()
            enhancedOverlay.alpha = 0f
            enhancedOverlay.isVisible = false
            enhancedOverlay.setImageBitmap(null)
            enhancedBitmap?.recycle()
            enhancedBitmap = null
            isSettingProcessedImage = false
        }
        // KMK <--
    }

    // KMK -->
    private fun notifyVisibleImageDisplayed() {
        val revision = imageRevision
        postOnAnimation {
            postOnAnimation displayed@{
                if (revision != imageRevision || !hasDisplayedImage) return@displayed
                val enhance = pendingInitialEnhancement
                pendingInitialEnhancement = null
                enhance?.invoke()
                if (isVisibleOnScreen()) {
                    ImageEnhancer.onVisibleImageDisplayed(
                        readerPage?.index ?: pageIndex,
                        enhancementVariant(),
                    )
                }
            }
        }
    }
    // KMK <--

    @CallSuper
    open fun onImageLoadError(error: Throwable?) {
        // KMK -->
        if (recoverEnhancedCacheLoad(error)) return
        // KMK <--
        onImageLoadError?.invoke(error)
        // KMK -->
        if (isSettingProcessedImage) {
            pageView?.alpha = 1f
            enhancedOverlay.setImageBitmap(null)
            enhancedOverlay.isVisible = false
            enhancedBitmap?.recycle()
            enhancedBitmap = null
            isSettingProcessedImage = false
        }
        // KMK <--
    }

    // KMK -->
    protected fun recoverEnhancedCacheLoad(error: Throwable?): Boolean {
        val file = currentCachedFile ?: return false
        val displayConfig = config ?: return false
        val originalFactory = originalImageSourceFactory ?: run {
            val stream = enhancementStreamOverride ?: originalStreamFn ?: readerPage?.stream ?: return false
            { stream().use { Buffer().readFrom(it) } }
        }
        val revision = imageRevision
        val retryEnhancement = enhancedRecoveryCount++ == 0
        currentCachedFile = null
        currentLoadedUri = null
        processingJob?.cancel()
        clearProcessedSwapView()
        pageView?.alpha = 1f
        enhancedOverlay.setImageBitmap(null)
        enhancedOverlay.isVisible = false
        enhancedBitmap?.recycle()
        enhancedBitmap = null
        isSettingProcessedImage = false
        logcat(LogPriority.WARN, error) { "ReaderPageImageView: Restoring original after enhanced cache load failed" }
        viewScope.launchIO {
            ImageEnhancementCache.discardCachedImage(file)
            val original = try {
                originalFactory() ?: throw IllegalStateException("Original image is unavailable")
            } catch (e: Exception) {
                withUIContext { if (revision == imageRevision) onImageLoadError(e) }
                return@launchIO
            }
            withUIContext {
                if (revision != imageRevision) {
                    original.close()
                    return@withUIContext
                }
                prepareNonAnimatedImageView()
                setNonAnimatedImage(original, displayConfig, originalStreamFn, allowEnhancement = retryEnhancement)
                if (!retryEnhancement) updateStatus(context.getString(R.string.reader_status_raw))
            }
        }
        return true
    }
    // KMK <--

    @CallSuper
    open fun onScaleChanged(newScale: Float) {
        onScaleChanged?.invoke(newScale)
        // KMK -->
        val animator = processedSwapAnimator
        if (animator?.isRunning == true) {
            post {
                if (processedSwapAnimator === animator && animator.isRunning) {
                    completeProcessedSwapTransition(notifyLoaded = true)
                }
            }
        }
        if (newScale != 1f && isSettingProcessedImage) {
            enhancedOverlay.animate().cancel()
            enhancedOverlay.isVisible = false
            enhancedOverlay.setImageBitmap(null)
            enhancedBitmap?.recycle()
            enhancedBitmap = null
            isSettingProcessedImage = false
            pageView?.alpha = 1f
        }
        // KMK <--
    }

    @CallSuper
    open fun onViewClicked() {
        onViewClicked?.invoke()
    }

    open fun onPageSelected(forward: Boolean) {
        // KMK -->
        val mId = readerPage?.chapter?.chapter?.manga_id ?: mangaId
        val cId = readerPage?.chapter?.chapter?.id ?: chapterId
        val pIdx = readerPage?.index ?: pageIndex
        val secondaryIdx = getSecondaryPageIndex()
        val secondaryVariant = getSecondaryPageVariant()

        if (controlsCurrentPageSelection && pIdx >= 0) {
            currentGlobalPageIndex = pIdx
            ImageEnhancer.reprioritizeAround(
                pageIndex = pIdx,
                pageVariant = enhancementVariant(),
                secondaryPageIndex = secondaryIdx,
                secondaryPageVariant = secondaryVariant,
            )
        }
        if (hasDisplayedImage) notifyVisibleImageDisplayed()

        if (hasDisplayedImage && pIdx >= 0 && mId != -1L && cId != -1L) {
            if (realCuganEnabled) {
                ImageEnhancementCache.init(context)
                val configHash = ImageEnhancementCache.getConfigHash(readerPreferences)
                startEnhancementPolling(mId, cId, pIdx, configHash)
            }
            val minKeepIdx = (pIdx - 2).coerceAtLeast(0)
            val maxKeepIdx = maxOf(pIdx, secondaryIdx ?: pIdx) + preloadSize
            ImageEnhancer.cancelRequestsLessThan(context.applicationContext, mId, cId, minKeepIdx)
            ImageEnhancer.cancelRequestsGreaterThan(context.applicationContext, mId, cId, maxKeepIdx)
        }

        val readySwapView = processedSwapView?.takeIf { it.isReady }
        with(readySwapView ?: pageView as? SubsamplingScaleImageView) {
            // KMK <--
            if (this == null) return
            if (isReady) {
                landscapeZoom(forward)
            } else {
                setOnImageEventListener(
                    object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                        override fun onReady() {
                            setupZoom(config)
                            landscapeZoom(forward)
                            this@ReaderPageImageView.onImageLoaded()
                        }

                        override fun onImageLoadError(e: Exception) {
                            onImageLoadError(e)
                        }
                    },
                )
            }
        }
    }

    private fun SubsamplingScaleImageView.landscapeZoom(forward: Boolean) {
        val config = config
        if (config != null &&
            config.landscapeZoom &&
            config.minimumScaleType == SCALE_TYPE_CENTER_INSIDE &&
            sWidth > sHeight &&
            scale == minScale
        ) {
            handler?.postDelayed(500) {
                val point = when (config.zoomStartPosition) {
                    ZoomStartPosition.LEFT -> if (forward) PointF(0F, 0F) else PointF(sWidth.toFloat(), 0F)
                    ZoomStartPosition.RIGHT -> if (forward) PointF(sWidth.toFloat(), 0F) else PointF(0F, 0F)
                    ZoomStartPosition.CENTER -> center
                }

                val targetScale = /* KMK --> */ when (config.landscapeZoomScaleType) {
                    LandscapeZoomScaleType.DOUBLE -> scale * 2
                    // KMK <--
                    else -> height.toFloat() / sHeight.toFloat()
                }
                (animateScaleAndCenter(targetScale, point) ?: return@postDelayed)
                    .withDuration(500)
                    .withEasing(EASE_IN_OUT_QUAD)
                    .withInterruptible(true)
                    .start()
            }
        }
    }

    fun setImage(drawable: Drawable, config: Config) {
        // KMK -->
        imageRevision++
        hasDisplayedImage = false
        pendingInitialEnhancement = null
        processingJob?.cancel()
        currentCachedFile = null
        enhancedRecoveryCount = 0
        originalStreamFn = null
        // KMK <--
        this.config = config
        if (drawable is Animatable) {
            prepareAnimatedImageView()
            setAnimatedImage(drawable, config)
        } else {
            prepareNonAnimatedImageView()
            setNonAnimatedImage(drawable, config)
        }
    }

    fun setImage(
        source: BufferedSource,
        isAnimated: Boolean,
        config: Config,
        // KMK -->
        streamFn: (() -> InputStream)? = null,
        // KMK <--
    ) {
        // KMK -->
        imageRevision++
        hasDisplayedImage = false
        pendingInitialEnhancement = null
        processingJob?.cancel()
        currentCachedFile = null
        enhancedRecoveryCount = 0
        originalStreamFn = streamFn
        // KMK <--
        this.config = config
        if (isAnimated) {
            prepareAnimatedImageView()
            setAnimatedImage(source, config)
        } else {
            prepareNonAnimatedImageView()
            setNonAnimatedImage(source, config /* KMK --> */, streamFn /* KMK <-- */)
        }
    }

    fun recycle() {
        // KMK -->
        imageRevision++
        hasDisplayedImage = false
        pendingInitialEnhancement = null
        updateStatus(null)
        currentCachedFile = null
        originalStreamFn = null
        clearProcessedSwapView()
        processingJob?.cancel()
        processingJob = null
        // KMK <--
        pageView?.let {
            when (it) {
                is SubsamplingScaleImageView -> it.recycle()
                is AppCompatImageView -> it.dispose()
            }
            it.isVisible = false
            // KMK -->
            enhancedOverlay.setImageBitmap(null)
            enhancedOverlay.isVisible = false
            enhancedBitmap?.recycle()
            enhancedBitmap = null
            isSettingProcessedImage = false
            currentLoadedUri = null
            invalidate()
            // KMK <--
        }
    }

    /**
     * Check if the image can be panned to the left
     */
    fun canPanLeft(): Boolean = canPan { it.left }

    /**
     * Check if the image can be panned to the right
     */
    fun canPanRight(): Boolean = canPan { it.right }

    // KMK -->
    /**
     * Check if the image can be panned up
     */
    fun canPanUp(): Boolean = canPan { it.top }

    /**
     * Check if the image can be panned down
     */
    fun canPanDown(): Boolean = canPan { it.bottom }
    // KMK <--

    /**
     * Check whether the image can be panned.
     * @param fn a function that returns the direction to check for
     */
    private fun canPan(fn: (RectF) -> Float): Boolean {
        (pageView as? SubsamplingScaleImageView)?.let { view ->
            RectF().let {
                view.getPanRemaining(it)
                return fn(it) > 1
            }
        }
        return false
    }

    /**
     * Pans the image to the left by a screen's width worth.
     */
    fun panLeft() {
        pan { center, view -> center.also { it.x -= view.width / view.scale } }
    }

    /**
     * Pans the image to the right by a screen's width worth.
     */
    fun panRight() {
        pan { center, view -> center.also { it.x += view.width / view.scale } }
    }

    // KMK -->
    /**
     * Pans the image down by a screen's height worth.
     */
    fun panDown() {
        pan { center, view -> center.also { it.y += view.height / view.scale } }
    }

    /**
     * Pans the image up by a screen's height worth.
     */
    fun panUp() {
        pan { center, view -> center.also { it.y -= view.height / view.scale } }
    }
    // KMK <--

    /**
     * Pans the image.
     * @param fn a function that computes the new center of the image
     */
    private fun pan(fn: (PointF, SubsamplingScaleImageView) -> PointF) {
        (pageView as? SubsamplingScaleImageView)?.let { view ->

            val target = fn(view.center ?: return, view)
            view.animateCenter(target)!!
                .withEasing(EASE_OUT_QUAD)
                .withDuration(250)
                .withInterruptible(true)
                .start()
        }
    }

    // KMK -->
    private fun createSubsamplingPageView(): SubsamplingScaleImageView {
        return if (isWebtoon) {
            WebtoonSubsamplingImageView(context)
        } else {
            SubsamplingScaleImageView(context)
        }.apply {
            setMaxTileSize(ImageUtil.hardwareBitmapThreshold)
            setDoubleTapZoomStyle(SubsamplingScaleImageView.ZOOM_FOCUS_CENTER)
            setPanLimit(SubsamplingScaleImageView.PAN_LIMIT_INSIDE)
            setMinimumTileDpi(180)
            setOnStateChangedListener(
                object : SubsamplingScaleImageView.OnStateChangedListener {
                    override fun onScaleChanged(newScale: Float, origin: Int) {
                        this@ReaderPageImageView.onScaleChanged(newScale)
                    }

                    override fun onCenterChanged(newCenter: PointF?, origin: Int) {
                        // Not used
                    }
                },
            )
            setOnClickListener { this@ReaderPageImageView.onViewClicked() }
        }
    }
    // KMK <--

    private fun prepareNonAnimatedImageView() {
        // KMK -->
        clearProcessedSwapView()
        // KMK <--
        if (pageView is SubsamplingScaleImageView) return
        removeView(pageView)

        pageView = createSubsamplingPageView()
        addView(pageView, MATCH_PARENT, MATCH_PARENT)
        // KMK -->
        bringEnhancementStatusToFront()
        // KMK <--
    }

    private fun SubsamplingScaleImageView.setupZoom(config: Config?) {
        // 5x zoom
        maxScale = scale * MAX_ZOOM_SCALE
        // KMK -->
        if (config?.disableZoomIn == true) {
            isZoomEnabled = false
        } else {
            if (config?.doubleTapZoom == false) {
                setDoubleTapZoomScale(scale)
            } else {
                // KMK <--
                setDoubleTapZoomScale(scale * 2)
            }
        }

        when (config?.zoomStartPosition) {
            ZoomStartPosition.LEFT -> setScaleAndCenter(scale, PointF(0F, 0F))
            ZoomStartPosition.RIGHT -> setScaleAndCenter(scale, PointF(sWidth.toFloat(), 0F))
            ZoomStartPosition.CENTER -> setScaleAndCenter(scale, center)
            null -> {}
        }
    }

    private fun setNonAnimatedImage(
        data: Any,
        config: Config,
        // KMK -->
        streamFn: (() -> InputStream)? = null,
        allowEnhancement: Boolean = true,
        // KMK <--
    ) = (pageView as? SubsamplingScaleImageView)?.apply {
        // KMK -->
        pendingInitialEnhancement = if (allowEnhancement && realCuganEnabled && pageIndex >= 0 && mangaId != -1L) {
            {
                processImageHelper(
                    streamFn = streamFn,
                    originalData = (data as? BitmapDrawable)?.bitmap,
                )
            }
        } else {
            null
        }
        // KMK <--
        setDoubleTapZoomDuration(config.zoomDuration.getSystemScaledDuration())
        setMinimumScaleType(config.minimumScaleType)
        setMinimumDpi(1) // Just so that very small image will be fit for initial load
        setCropBorders(config.cropBorders)
        setOnImageEventListener(
            object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                override fun onReady() {
                    setupZoom(config)
                    if (isVisibleOnScreen()) landscapeZoom(true)
                    this@ReaderPageImageView.onImageLoaded()
                }

                override fun onImageLoadError(e: Exception) {
                    this@ReaderPageImageView.onImageLoadError(e)
                }
            },
        )

        when (data) {
            is BitmapDrawable -> {
                setImage(ImageSource.bitmap(data.bitmap))
                isVisible = true
            }
            is BufferedSource -> {
                if (!isWebtoon || alwaysDecodeLongStripWithSSIV) {
                    setHardwareConfig(ImageUtil.canUseHardwareBitmap(data))
                    setImage(ImageSource.inputStream(data.inputStream()))
                    isVisible = true
                    return@apply
                }

                ImageRequest.Builder(context)
                    .data(data)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .target(
                        onSuccess = { result ->
                            val image = result as BitmapImage
                            setImage(ImageSource.bitmap(image.bitmap))
                            isVisible = true
                        },
                    )
                    .listener(
                        onError = { _, result ->
                            onImageLoadError(result.throwable)
                        },
                    )
                    .size(ViewSizeResolver(this@ReaderPageImageView))
                    .precision(Precision.INEXACT)
                    .cropBorders(config.cropBorders)
                    .customDecoder(true)
                    .crossfade(false)
                    .build()
                    .let(context.imageLoader::enqueue)
            }
            else -> {
                throw IllegalArgumentException("Not implemented for class ${data::class.simpleName}")
            }
        }
    }

    private fun prepareAnimatedImageView() {
        if (pageView is AppCompatImageView) return
        removeView(pageView)

        pageView = if (isWebtoon) {
            AppCompatImageView(context)
        } else {
            PhotoView(context)
        }.apply {
            adjustViewBounds = true

            if (this is PhotoView) {
                setScaleLevels(1F, 2F, MAX_ZOOM_SCALE)
                // Force 2 scale levels on double tap
                setOnDoubleTapListener(
                    object : GestureDetector.SimpleOnGestureListener() {
                        override fun onDoubleTap(e: MotionEvent): Boolean {
                            if (scale > 1F) {
                                setScale(1F, e.x, e.y, true)
                            } else {
                                setScale(2F, e.x, e.y, true)
                            }
                            return true
                        }

                        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                            this@ReaderPageImageView.onViewClicked()
                            return super.onSingleTapConfirmed(e)
                        }
                    },
                )
                setOnScaleChangeListener { _, _, _ ->
                    this@ReaderPageImageView.onScaleChanged(scale)
                }
            }
        }
        addView(pageView, MATCH_PARENT, MATCH_PARENT)
        // KMK -->
        bringEnhancementStatusToFront()
        // KMK <--
    }

    private fun setAnimatedImage(
        data: Any,
        config: Config,
    ) = (pageView as? AppCompatImageView)?.apply {
        if (this is PhotoView) {
            setZoomTransitionDuration(config.zoomDuration.getSystemScaledDuration())
        }

        val request = ImageRequest.Builder(context)
            .data(data)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .target(
                onSuccess = { result ->
                    val drawable = result.asDrawable(context.resources)
                    setImageDrawable(drawable)
                    (drawable as? Animatable)?.start()
                    isVisible = true
                    this@ReaderPageImageView.onImageLoaded()
                },
            )
            .listener(
                onError = { _, result ->
                    onImageLoadError(result.throwable)
                },
            )
            .crossfade(false)
            // KMK -->
            .allowHardware(false) // Disable hardware bitmaps for GIFs
            // KMK <--
            .build()
        context.imageLoader.enqueue(request)
    }

    private fun Int.getSystemScaledDuration(): Int {
        return (this * context.animatorDurationScale).toInt().coerceAtLeast(1)
    }

    /**
     * All of the config except [zoomDuration] will only be used for non-animated image.
     */
    data class Config(
        val zoomDuration: Int,
        val minimumScaleType: Int = SCALE_TYPE_CENTER_INSIDE,
        val cropBorders: Boolean = false,
        val zoomStartPosition: ZoomStartPosition = ZoomStartPosition.CENTER,
        val landscapeZoom: Boolean = false,
        // KMK -->
        val disableZoomIn: Boolean = false,
        val doubleTapZoom: Boolean = true,
        val landscapeZoomScaleType: LandscapeZoomScaleType = LandscapeZoomScaleType.FIT,
        // KMK <--
    )

    enum class ZoomStartPosition {
        LEFT,
        CENTER,
        RIGHT,
    }

    // KMK -->
    protected open fun getSecondaryPageIndex(): Int? = null

    protected open fun getSecondaryPageVariant(): String = ""

    protected fun markInitialEnhancedFile(file: File?) {
        if (file == null) return
        currentCachedFile = file
        currentLoadedUri = file.toURI().toString()
        updateStatus(context.getString(R.string.reader_status_processed))
    }

    private fun SubsamplingScaleImageView.setImageWithCurrentCrop(source: ImageSource) {
        setCropBorders(config?.cropBorders == true)
        setImage(source)
    }

    private fun clearProcessedSwapView() {
        processedSwapAnimator?.run {
            removeAllUpdateListeners()
            removeAllListeners()
            cancel()
        }
        processedSwapAnimator = null

        val swapView = processedSwapView
        val outgoingView = outgoingProcessedView
        if (swapView != null) {
            currentLoadedUri = null
            if (pageView === swapView) {
                pageView = outgoingView
            }
            removeSubsamplingPageView(swapView)
        }
        outgoingView?.alpha = 1f
        outgoingView?.clipBounds = null
        processedSwapView = null
        outgoingProcessedView = null
    }

    private fun completeProcessedSwapTransition(notifyLoaded: Boolean) {
        processedSwapAnimator?.run {
            removeAllUpdateListeners()
            removeAllListeners()
            cancel()
        }
        processedSwapAnimator = null

        val swapView = processedSwapView ?: return
        swapView.alpha = 1f
        swapView.clipBounds = null
        pageView = swapView

        outgoingProcessedView?.let { outgoingView ->
            if (outgoingView !== swapView) {
                removeSubsamplingPageView(outgoingView)
            }
        }
        processedSwapView = null
        outgoingProcessedView = null

        if (notifyLoaded) {
            onImageLoaded()
        }
    }

    private fun removeSubsamplingPageView(view: SubsamplingScaleImageView) {
        view.setOnStateChangedListener(null)
        view.setOnImageEventListener(null)
        removeView(view)
        view.recycle()
    }

    private fun displayedImageRect(view: SubsamplingScaleImageView): RectF? {
        val center = view.center ?: return null
        val scale = view.scale
        val sourceWidth = view.sWidth
        val sourceHeight = view.sHeight
        if (scale <= 0f || sourceWidth <= 0 || sourceHeight <= 0 || view.width <= 0 || view.height <= 0) {
            return null
        }

        val left = view.width / 2f - center.x * scale
        val top = view.height / 2f - center.y * scale
        return RectF(
            left,
            top,
            left + sourceWidth * scale,
            top + sourceHeight * scale,
        )
    }

    private fun animateProcessedSwap(
        activeView: SubsamplingScaleImageView,
        targetConfig: Config?,
        setImageBlock: SubsamplingScaleImageView.() -> Unit,
    ) {
        val targetScale = activeView.scale
        val targetCenter = activeView.center?.let { PointF(it.x, it.y) }
        val targetMinScale = activeView.minScale
        val targetWidth = activeView.sWidth
        val targetHeight = activeView.sHeight
        val revealStart = processedTransitionStartFraction.coerceIn(0f, 1f)
        val revealEnd = processedTransitionEndFraction.coerceIn(revealStart, 1f)
        outgoingProcessedView = activeView
        val swapView = createSubsamplingPageView().apply {
            alpha = 0f
            isVisible = true
            setDoubleTapZoomDuration((targetConfig?.zoomDuration ?: 500).getSystemScaledDuration())
            setMinimumScaleType(targetConfig?.minimumScaleType ?: SCALE_TYPE_CENTER_INSIDE)
            setMinimumDpi(1)
            setCropBorders(targetConfig?.cropBorders ?: false)
            setOnImageEventListener(
                object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                    override fun onReady() {
                        if (processedSwapView !== this@apply) return

                        setupZoom(targetConfig)

                        val wasZoomed =
                            targetScale > 0f &&
                                targetCenter != null &&
                                targetMinScale > 0f &&
                                targetWidth > 0 &&
                                targetHeight > 0 &&
                                targetScale > targetMinScale + 0.01f

                        if (wasZoomed) {
                            val zoomFactor = targetScale / targetMinScale
                            val mappedCenter = PointF(
                                (targetCenter.x / targetWidth) * sWidth,
                                (targetCenter.y / targetHeight) * sHeight,
                            )
                            val mappedScale = (minScale * zoomFactor).coerceIn(minScale, maxScale)
                            setScaleAndCenter(mappedScale, mappedCenter)
                        } else if (isVisibleOnScreen()) {
                            landscapeZoom(true)
                        }

                        val readyView = this@apply
                        this@ReaderPageImageView.post {
                            if (processedSwapView === readyView && readyView.isAttachedToWindow &&
                                processedSwapAnimator == null
                            ) {
                                startProcessedSwapTransition(readyView, revealStart, revealEnd)
                            }
                        }
                    }

                    override fun onImageLoadError(e: Exception) {
                        if (processedSwapView !== this@apply) return
                        clearProcessedSwapView()
                        this@ReaderPageImageView.onImageLoadError(e)
                    }
                },
            )
        }
        processedSwapView = swapView
        addView(swapView, 0, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        swapView.setImageBlock()
    }

    private fun startProcessedSwapTransition(swapView: SubsamplingScaleImageView, revealStart: Float, revealEnd: Float) {
        swapView.bringToFront()
        bringEnhancementStatusToFront()
        pageView = swapView
        val imageRect = displayedImageRect(swapView)
        val contentLeft = imageRect?.left ?: 0f
        val contentWidth = imageRect?.width() ?: swapView.width.toFloat()
        val viewWidth = swapView.width.coerceAtLeast(1)
        val clipLeft = (contentLeft + contentWidth * revealStart)
            .roundToInt()
            .coerceIn(0, viewWidth - 1)
        val clipRight = (contentLeft + contentWidth * revealEnd)
            .roundToInt()
            .coerceIn(clipLeft + 1, viewWidth)
        swapView.clipBounds = Rect(clipLeft, 0, clipRight, swapView.height)

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = PROCESSED_SWAP_DURATION_MS
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener { swapView.alpha = it.animatedValue as Float }
            doOnEnd {
                if (processedSwapAnimator === this) {
                    processedSwapAnimator = null
                    completeProcessedSwapTransition(notifyLoaded = true)
                }
            }
        }
        processedSwapAnimator = animator
        animator.start()
    }

    protected fun setProcessedSource(
        file: File,
        transformedSource: BufferedSource,
        forceRefresh: Boolean = false,
    ) {
        val cachedConfig = file.name.substringAfter('_').removeSuffix(".webp")
        val currentConfig = currentEnhancementConfigHash()
        if (!realCuganEnabled || (cachedConfig != currentConfig && !cachedConfig.startsWith("${currentConfig}_"))) {
            transformedSource.close()
            return
        }
        val uriString = file.toURI().toString()
        if (!forceRefresh && currentLoadedUri == uriString) {
            transformedSource.close()
            return
        }
        currentCachedFile = file
        updateStatus(context.getString(R.string.reader_status_processed))

        processedSwapView?.let { pendingView ->
            if (pageView === pendingView) {
                completeProcessedSwapTransition(notifyLoaded = false)
            } else {
                clearProcessedSwapView()
            }
        }
        val activeView = pageView as? SubsamplingScaleImageView
        if (activeView != null) {
            animateProcessedSwap(activeView, config) {
                setHardwareConfig(ImageUtil.canUseHardwareBitmap(transformedSource.peek()))
                setImageWithCurrentCrop(ImageSource.inputStream(transformedSource.inputStream()))
            }
        } else {
            transformedSource.close()
        }
        currentLoadedUri = uriString
        isVisible = true
    }

    private fun enhancementVariant(): String {
        return enhancementVariantOverride ?: readerPage?.enhancementKeySuffix.orEmpty()
    }

    private fun currentEnhancementConfigHash(): String = ImageEnhancementCache.getConfigHash(readerPreferences)

    private fun buildEnhancementDataProvider(
        streamFn: (() -> InputStream)? = null,
        originalData: Any? = null,
    ): (() -> Any?)? {
        fun buffered(stream: (() -> InputStream)?): (() -> Any?)? {
            return stream?.let { source ->
                {
                    try {
                        source().use { input -> Buffer().readFrom(input) }
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        }

        enhancementStreamOverride?.let { enhancedStream ->
            return buffered(enhancedStream)
        }

        readerPage?.let { page ->
            return buffered(page.stream) ?: page.imageUrl?.let { { it } }
        }

        return when (originalData) {
            is ReaderPage -> buffered(originalData.stream) ?: originalData.imageUrl?.let { { it } }
            null -> buffered(streamFn)
            else -> buffered(streamFn) ?: { originalData }
        }
    }

    private fun enqueueEnhancement(
        mId: Long,
        cId: Long,
        pIdx: Int,
        highPriority: Boolean,
        streamFn: (() -> InputStream)? = null,
        originalData: Any? = null,
    ) {
        val dataProvider = buildEnhancementDataProvider(streamFn, originalData) ?: return
        ImageEnhancer.enhanceLazy(
            context = context.applicationContext,
            mangaId = mId,
            chapterId = cId,
            pageIndex = pIdx,
            highPriority = highPriority,
            pageVariant = enhancementVariant(),
            dataProvider = dataProvider,
        )
    }

    fun promoteEnhancementRequest(highPriority: Boolean = true) {
        if (!realCuganEnabled) return

        val mId = readerPage?.chapter?.chapter?.manga_id ?: mangaId
        val cId = readerPage?.chapter?.chapter?.id ?: chapterId
        val pIdx = readerPage?.index ?: pageIndex
        if (pIdx < 0 || mId == -1L || cId == -1L) return

        ImageEnhancementCache.init(context)
        val configHash = ImageEnhancementCache.getConfigHash(readerPreferences)
        val pageVariant = enhancementVariant()

        if (ImageEnhancementCache.getCachedImage(mId, cId, pIdx, configHash, pageVariant) != null) return
        if (ImageEnhancementCache.isSkipped(mId, cId, pIdx, configHash, pageVariant)) return

        enqueueEnhancement(mId, cId, pIdx, highPriority)
    }

    private fun requeueEnhancement(
        mId: Long,
        cId: Long,
        pIdx: Int,
        triggerData: Any?,
        streamFn: (() -> InputStream)? = null,
        forceCurrentPage: Boolean = false,
    ) {
        val dataProvider = buildEnhancementDataProvider(streamFn, triggerData) ?: return
        val isCurrent = forceCurrentPage || pIdx == currentGlobalPageIndex || pIdx == ImageEnhancer.targetPageIndex
        ImageEnhancer.enhanceLazy(
            context = context.applicationContext,
            mangaId = mId,
            chapterId = cId,
            pageIndex = pIdx,
            highPriority = isCurrent,
            pageVariant = enhancementVariant(),
            dataProvider = dataProvider,
        )
    }

    private suspend fun healInvalidEnhancedCache(
        mId: Long,
        cId: Long,
        pIdx: Int,
        configHash: String,
        triggerData: Any?,
        streamFn: (() -> InputStream)? = null,
        forceCurrentPage: Boolean = false,
    ) {
        val pageVariant = enhancementVariant()
        ImageEnhancementCache.removeCachedImage(mId, cId, pIdx, configHash, pageVariant)

        withUIContext {
            pageView?.alpha = 1f
            enhancedOverlay.setImageBitmap(null)
            enhancedOverlay.isVisible = false
            enhancedBitmap?.recycle()
            enhancedBitmap = null
            isSettingProcessedImage = false
            updateStatus(context.getString(R.string.reader_status_processing))
        }

        requeueEnhancement(mId, cId, pIdx, triggerData, streamFn, forceCurrentPage)
    }

    private fun SubsamplingScaleImageView.processImageHelper(
        streamFn: (() -> InputStream)? = null,
        originalData: Any? = null,
    ) {
        if (isSettingProcessedImage) return
        if (!realCuganEnabled) {
            updateStatus(context.getString(R.string.reader_status_raw))
            return
        }

        val mId = readerPage?.chapter?.chapter?.manga_id ?: mangaId
        val cId = readerPage?.chapter?.chapter?.id ?: chapterId
        val pIdx = readerPage?.index ?: pageIndex
        if (pIdx < 0 || mId == -1L || cId == -1L) return

        ImageEnhancementCache.init(context)
        val configHash = ImageEnhancementCache.getConfigHash(readerPreferences)
        val pageVariant = enhancementVariant()

        if (ImageEnhancementCache.isCached(mId, cId, pIdx, configHash, pageVariant)) {
            startEnhancementPolling(mId, cId, pIdx, configHash, originalData, streamFn)
            return
        }

        if (ImageEnhancementCache.isSkipped(mId, cId, pIdx, configHash, pageVariant)) {
            updateStatus(context.getString(R.string.reader_status_raw))
            return
        }

        val triggerDataProvider = buildEnhancementDataProvider(streamFn, originalData)
        if (triggerDataProvider != null) {
            val isFocusedTarget = ImageEnhancer.isFocusedTarget(pIdx, pageVariant)
            val isInitialTargetPage = currentGlobalPageIndex < 0 && pIdx == ImageEnhancer.targetPageIndex
            val canEnqueueNow = currentGlobalPageIndex >= 0 || isInitialTargetPage

            if (canEnqueueNow) {
                ImageEnhancer.enhanceLazy(
                    context = context.applicationContext,
                    mangaId = mId,
                    chapterId = cId,
                    pageIndex = pIdx,
                    highPriority = isFocusedTarget,
                    pageVariant = pageVariant,
                    dataProvider = triggerDataProvider,
                )
            }
        }

        startEnhancementPolling(mId, cId, pIdx, configHash, originalData, streamFn)
    }

    private fun startEnhancementPolling(
        mId: Long,
        cId: Long,
        pIdx: Int,
        configHash: String,
        originalData: Any? = null,
        streamFn: (() -> InputStream)? = null,
    ) {
        val key = EnhancementPollKey(imageRevision, mId, cId, pIdx, enhancementVariant(), configHash)
        if (processingKey == key && processingJob?.isActive == true) return
        processingJob?.cancel()
        processingKey = key
        processingJob = viewScope.launchIO {
            val pageVariant = key.pageVariant
            val cacheEvents = ImageEnhancementCache.events
                .filter { it.affects(mId, cId, pIdx, configHash, pageVariant) }
                .produceIn(this)
            try {
                var wasEnhancing = false
                var shouldCheckCache = true
                while (isActive) {
                    val checkedCache = shouldCheckCache
                    if (shouldCheckCache) {
                        shouldCheckCache = false
                        if (ImageEnhancementCache.isSkipped(mId, cId, pIdx, configHash, pageVariant)) {
                            withUIContext { updateStatus(context.getString(R.string.reader_status_raw)) }
                            return@launchIO
                        }
                        val file = ImageEnhancementCache.getCachedImage(mId, cId, pIdx, configHash, pageVariant)
                        if (file != null) {
                            val alreadyDisplayed = withUIContext {
                                if (key.revision == imageRevision && currentLoadedUri == file.toURI().toString()) {
                                    updateStatus(context.getString(R.string.reader_status_processed))
                                    true
                                } else {
                                    false
                                }
                            }
                            if (alreadyDisplayed) return@launchIO

                            val transformedSource = enhancedImageSourceFactory?.invoke(file)
                            if (transformedSource != null) {
                                withUIContext {
                                    if (key.revision == imageRevision) {
                                        setProcessedSource(file, transformedSource = transformedSource)
                                    } else {
                                        transformedSource.close()
                                    }
                                }
                                return@launchIO
                            }

                            val source = ImageEnhancementCache.readCachedImage(file)
                            if (source != null) {
                                withUIContext {
                                    if (key.revision == imageRevision) {
                                        setProcessedSource(file, transformedSource = source)
                                    } else {
                                        source.close()
                                    }
                                }
                                return@launchIO
                            } else {
                                healInvalidEnhancedCache(
                                    mId = mId,
                                    cId = cId,
                                    pIdx = pIdx,
                                    configHash = configHash,
                                    triggerData = originalData,
                                    streamFn = streamFn,
                                    forceCurrentPage = pIdx == currentGlobalPageIndex,
                                )
                            }
                        }
                    }

                    if (ImageEnhancer.isActivelyProcessing(mId, cId, pIdx, pageVariant)) {
                        wasEnhancing = true
                        updateStatus(context.activeEnhancementLabel(mId, cId, pIdx, pageVariant))
                    } else if (ImageEnhancer.hasRequest(mId, cId, pIdx, pageVariant)) {
                        if (!wasEnhancing) {
                            updateStatus(context.getString(R.string.reader_status_queued))
                        } else {
                            updateStatus(context.getString(R.string.reader_status_finishing))
                        }
                    } else {
                        if (!checkedCache) {
                            shouldCheckCache = true
                            continue
                        }
                        val current = currentGlobalPageIndex
                        val shouldHeal = pIdx >= current && pIdx <= current + preloadSize
                        if (shouldHeal && !ImageEnhancementCache.isSkipped(mId, cId, pIdx, configHash, pageVariant)) {
                            val isCurrent = ImageEnhancer.isFocusedTarget(pIdx, pageVariant)
                            enqueueEnhancement(
                                mId,
                                cId,
                                pIdx,
                                highPriority = isCurrent,
                                originalData = originalData,
                                streamFn = streamFn,
                            )
                        } else {
                            updateStatus(context.getString(R.string.reader_status_raw))
                            delay(2000)
                            return@launchIO
                        }
                    }

                    val event = withTimeoutOrNull(500) {
                        cacheEvents.receive()
                    }
                    shouldCheckCache = event is ImageEnhancementCache.CacheEvent.Saved ||
                        event is ImageEnhancementCache.CacheEvent.Skipped ||
                        !ImageEnhancer.hasRequest(mId, cId, pIdx, pageVariant)
                }
            } catch (_: CancellationException) {
                return@launchIO
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "ReaderPageImageView: Error in polling for page $pIdx" }
            } catch (e: OutOfMemoryError) {
                logcat(LogPriority.ERROR, e) { "ReaderPageImageView: Not enough memory for enhanced page $pIdx" }
                updateStatus(context.getString(R.string.reader_status_raw))
            } finally {
                cacheEvents.cancel()
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        imageRevision++
        currentCachedFile = null
        processingJob?.cancel()
        processingJob = null

        enhancedOverlay.setImageBitmap(null)
        enhancedBitmap?.recycle()
        enhancedBitmap = null
        isSettingProcessedImage = false
        currentLoadedUri = null
        clearProcessedSwapView()
    }

    companion object {
        var currentGlobalPageIndex: Int = -1
    }
    // KMK <--
}

private const val MAX_ZOOM_SCALE = 5F
// KMK -->
private const val PROCESSED_SWAP_DURATION_MS = 280L
// KMK <--
