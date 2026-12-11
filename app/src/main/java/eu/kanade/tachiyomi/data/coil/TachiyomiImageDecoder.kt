package eu.kanade.tachiyomi.data.coil

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DecodeResult
import coil3.decode.DecodeUtils
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.request.bitmapConfig
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.waifu2x.ImageEnhancementProcessor
import mihon.core.archive.CbzCrypto
import mihon.core.archive.CbzCrypto.getCoverStream
import mihon.core.archive.archiveReader
import okio.BufferedSource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.decoder.ImageDecoder
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.BufferedInputStream

/**
 * A [Decoder] that uses built-in [ImageDecoder] to decode images that is not supported by the system.
 */
class TachiyomiImageDecoder(private val resources: ImageSource, private val options: Options) : Decoder {
    private val context = Injekt.get<Application>()

    override suspend fun decode(): DecodeResult {
        // KMK -->
        ImageEnhancementProcessor.decodeCached(options)?.let { cachedBitmap ->
            var resultBitmap = cachedBitmap
            if (
                options.bitmapConfig == Bitmap.Config.HARDWARE &&
                ImageUtil.canUseHardwareBitmap(resultBitmap)
            ) {
                val hwBitmap = resultBitmap.copy(Bitmap.Config.HARDWARE, false)
                if (hwBitmap != null) {
                    resultBitmap.recycle()
                    resultBitmap = hwBitmap
                }
            }
            return DecodeResult(
                image = resultBitmap.asImage(),
                isSampled = false,
            )
        }
        val decodeAtSourceResolution = ImageEnhancementProcessor.shouldDecodeAtSourceResolution(options)
        // KMK <--
        // SY -->
        var coverStream: BufferedInputStream? = null
        if (resources.sourceOrNull()?.peek()?.use { CbzCrypto.detectCoverImageArchive(it.inputStream()) } == true) {
            if (resources.source().peek().use { ImageUtil.findImageType(it.inputStream()) == null }) {
                coverStream = UniFile.fromFile(resources.file().toFile())
                    ?.archiveReader(context = context)
                    ?.getCoverStream()
            }
        }
        // KMK -->
        var sampleSize = 1
        var bitmap: Bitmap? = resources.sourceOrNull()?.use { source ->
            val decoder = coverStream.use { cover ->
                ImageDecoder.newInstance(
                    cover ?: if (options.enhanced) source.peek().inputStream() else source.inputStream(),
                    options.cropBorders,
                    displayProfile,
                )
            }
            var decoded: Bitmap? = if (decoder != null && decoder.width > 0 && decoder.height > 0) {
                try {
                    val srcWidth = decoder.width
                    val srcHeight = decoder.height

                    val dstWidth = options.size.widthPx(options.scale) { srcWidth }
                    val dstHeight = options.size.heightPx(options.scale) { srcHeight }

                    sampleSize = if (decodeAtSourceResolution) {
                        1
                    } else {
                        DecodeUtils.calculateInSampleSize(
                            srcWidth = srcWidth,
                            srcHeight = srcHeight,
                            dstWidth = dstWidth,
                            dstHeight = dstHeight,
                            scale = options.scale,
                        )
                    }

                    decoder.decode(sampleSize = sampleSize)
                } finally {
                    decoder.recycle()
                }
            } else {
                decoder?.recycle()
                null
            }

            if (decoded == null && options.enhanced) {
                val byteBuf = source.peek().readByteArray()
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(byteBuf, 0, byteBuf.size, bounds)
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    val dstWidth = options.size.widthPx(options.scale) { bounds.outWidth }
                    val dstHeight = options.size.heightPx(options.scale) { bounds.outHeight }
                    sampleSize = if (decodeAtSourceResolution) {
                        1
                    } else {
                        DecodeUtils.calculateInSampleSize(
                            srcWidth = bounds.outWidth,
                            srcHeight = bounds.outHeight,
                            dstWidth = dstWidth,
                            dstHeight = dstHeight,
                            scale = options.scale,
                        )
                    }
                    val decodeOpts = BitmapFactory.Options().apply {
                        inSampleSize = sampleSize
                        inPreferredConfig = if (options.bitmapConfig == Bitmap.Config.HARDWARE) {
                            Bitmap.Config.ARGB_8888
                        } else {
                            options.bitmapConfig
                        }
                    }
                    decoded = BitmapFactory.decodeByteArray(byteBuf, 0, byteBuf.size, decodeOpts)
                }
            }
            decoded
        }
        // SY <--

        check(bitmap != null) { "Failed to decode image" }

        if (options.enhanced) {
            bitmap = ImageEnhancementProcessor.enhanceIfNeeded(bitmap, options)
        }
        // KMK <--

        if (
            options.bitmapConfig == Bitmap.Config.HARDWARE &&
            ImageUtil.canUseHardwareBitmap(bitmap)
        ) {
            val hwBitmap = bitmap.copy(Bitmap.Config.HARDWARE, false)
            if (hwBitmap != null) {
                bitmap.recycle()
                bitmap = hwBitmap
            }
        }

        return DecodeResult(
            image = bitmap.asImage(),
            isSampled = sampleSize > 1,
        )
    }

    class Factory : Decoder.Factory {

        override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder? {
            return if (options.customDecoder || /* KMK --> */ options.enhanced || /* KMK <-- */ isApplicable(result.source.source())) {
                TachiyomiImageDecoder(result.source, options)
            } else {
                null
            }
        }

        private fun isApplicable(source: BufferedSource): Boolean {
            val type = source.peek().inputStream().buffered().use { stream ->
                ImageUtil.findImageType(stream)
            }
            // SY -->
            source.peek().inputStream().use { stream ->
                if (CbzCrypto.detectCoverImageArchive(stream)) return true
            }
            // SY <--
            return when (type) {
                ImageUtil.ImageType.AVIF, ImageUtil.ImageType.JXL, ImageUtil.ImageType.HEIF -> true
                else -> false
            }
        }

        override fun equals(other: Any?) = other is Factory

        override fun hashCode() = javaClass.hashCode()
    }

    companion object {
        var displayProfile: ByteArray? = null
    }
}
