package com.iris.gallery.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.iris.gallery.data.MediaImage
import com.iris.gallery.data.hasPairedRaw
import com.iris.gallery.data.isGif
import com.iris.gallery.data.isMotionPhoto
import com.iris.gallery.data.isPanorama
import com.iris.gallery.data.isRaw
import com.iris.gallery.data.isSvg
import com.iris.gallery.data.livpJpegCacheFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
private val ThumbnailDecodeDispatcher = Dispatchers.IO.limitedParallelism(4)

@OptIn(ExperimentalCoroutinesApi::class)
private val ThumbnailPrefetchDispatcher = Dispatchers.IO.limitedParallelism(2)

@OptIn(ExperimentalCoroutinesApi::class)
internal val VideoThumbnailDispatcher = Dispatchers.IO.limitedParallelism(2)

@OptIn(ExperimentalCoroutinesApi::class)
private val BadgeProbeDispatcher = Dispatchers.IO.limitedParallelism(2)

@OptIn(ExperimentalCoroutinesApi::class)
private val DiskCacheWriteDispatcher = Dispatchers.IO.limitedParallelism(1)

private val DiskCacheScope = CoroutineScope(SupervisorJob() + DiskCacheWriteDispatcher)

/**
 * Lightweight persistent disk thumbnail cache for non-private gallery media.
 * Stores tiny WebP thumbnails prefixed with a 28-byte binary header:
 * [magic: Int][dateModified: Long][sizeBytes: Long][orientation: Int][flags: Int]
 * Never caches Vault, Trash, or app-private files.
 */
private object DiskThumbnailCache {
    private const val DIR_NAME = "iris_thumbs_v1"
    private const val HEADER_MAGIC = 0x49525431 // "IRT1"
    private const val HEADER_BYTES = 28
    private const val FLAG_HAS_ALPHA = 1 shl 0
    private const val FLAG_IS_HDR = 1 shl 1
    private const val MAX_CACHE_BYTES = 96L * 1024L * 1024L
    private const val TRIM_TARGET_BYTES = 72L * 1024L * 1024L

    private val writesSinceTrim = AtomicInteger(0)

    private fun isCacheable(context: Context, image: MediaImage): Boolean {
        if (image.id <= 0L) return false
        if (image.path.startsWith(context.filesDir.absolutePath)) return false
        return true
    }

    private fun cacheFile(context: Context, imageId: Long, targetSizePx: Int): File {
        val dir = File(context.cacheDir, DIR_NAME)
        return File(dir, "${imageId}_${targetSizePx}.irt")
    }

    fun read(context: Context, image: MediaImage, targetSizePx: Int): Bitmap? {
        if (!isCacheable(context, image)) return null
        val file = cacheFile(context, image.id, targetSizePx)
        if (!file.exists()) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size <= HEADER_BYTES) return null

        val header = ByteBuffer.wrap(bytes, 0, HEADER_BYTES)
        val magic = header.int
        val dateMod = header.long
        val sizeBytes = header.long
        val orientation = header.int
        val flags = header.int
        if (magic != HEADER_MAGIC ||
            dateMod != image.dateModified ||
            sizeBytes != image.sizeBytes ||
            orientation != image.orientation
        ) {
            return null
        }

        val hasAlpha = (flags and FLAG_HAS_ALPHA) != 0
        val isHdr = (flags and FLAG_IS_HDR) != 0
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = if (hasAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        val bmp = runCatching {
            BitmapFactory.decodeByteArray(bytes, HEADER_BYTES, bytes.size - HEADER_BYTES, opts)
        }.getOrNull() ?: return null

        if (isHdr) {
            ThumbnailCache.setHdr(image.id, true)
        }
        return bmp
    }

    fun writeAsync(context: Context, image: MediaImage, targetSizePx: Int, bitmap: Bitmap, isHdr: Boolean) {
        if (!isCacheable(context, image)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) return
        val appContext = context.applicationContext
        val hasAlpha = bitmap.hasAlpha()
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        val quality = if (hasAlpha) 86 else 80
        // Compress on the background writer thread; guard against recycled bitmaps.
        DiskCacheScope.launch {
            runCatching {
                if (bitmap.isRecycled) return@launch
                val dir = File(appContext.cacheDir, DIR_NAME)
                if (!dir.exists()) dir.mkdirs()
                val encoded = ByteArrayOutputStream(16_384)
                val ok = bitmap.compress(format, quality, encoded)
                if (!ok || encoded.size() == 0) return@launch

                val flags = (if (hasAlpha) FLAG_HAS_ALPHA else 0) or (if (isHdr) FLAG_IS_HDR else 0)
                val header = ByteBuffer.allocate(HEADER_BYTES)
                    .putInt(HEADER_MAGIC)
                    .putLong(image.dateModified)
                    .putLong(image.sizeBytes)
                    .putInt(image.orientation)
                    .putInt(flags)
                    .array()

                val target = File(dir, "${image.id}_${targetSizePx}.irt")
                val tmp = File(dir, "${image.id}_${targetSizePx}.tmp")
                FileOutputStream(tmp).use { out ->
                    out.write(header)
                    encoded.writeTo(out)
                }
                if (!tmp.renameTo(target)) {
                    runCatching { target.delete() }
                    if (!tmp.renameTo(target)) {
                        runCatching { tmp.delete() }
                    }
                }
                if (writesSinceTrim.incrementAndGet() >= 150) {
                    writesSinceTrim.set(0)
                    trimIfNeeded(dir)
                }
            }
        }
    }

    private fun trimIfNeeded(dir: File) {
        val files = dir.listFiles() ?: return
        var total = 0L
        for (f in files) {
            if (f.isFile) total += f.length()
        }
        if (total <= MAX_CACHE_BYTES) return
        files.sortBy { it.lastModified() }
        for (f in files) {
            if (total <= TRIM_TARGET_BYTES) break
            if (f.isFile) {
                val len = f.length()
                if (f.delete()) {
                    total -= len
                }
            }
        }
    }
}

object ThumbnailCache {
    private val maxKilobytes = (Runtime.getRuntime().maxMemory() / 1024 / 4).toInt() // 25% heap
    private val cache = object : LruCache<Long, Bitmap>(maxKilobytes) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.allocationByteCount / 1024
    }

    fun get(key: Long): Bitmap? = cache.get(key)
    fun put(key: Long, bitmap: Bitmap) = cache.put(key, bitmap)

    // Must cover every size getThumbnailTargetSizePx can return, or stale entries survive remove().
    private val bucketSizes = listOf(180, 256, 320, 384, 512, 768)

    fun cacheKeyFor(id: Long, targetSizePx: Int): Long =
        (id shl 16) xor (targetSizePx.toLong() and 0xFFFFL)

    fun hasExact(id: Long, targetSizePx: Int): Boolean =
        cache.get(cacheKeyFor(id, targetSizePx)) != null

    fun findForImage(id: Long): Bitmap? {
        for (bucket in bucketSizes) {
            val key = cacheKeyFor(id, bucket)
            cache.get(key)?.let { return it }
        }
        return null
    }

    fun remove(id: Long) {
        cache.remove(id)
        for (bucket in bucketSizes) {
            cache.remove(cacheKeyFor(id, bucket))
        }
    }

    fun clear() {
        cache.evictAll()
        hdrCache.evictAll()
        depthCache.evictAll()
    }

    private val hdrCache = LruCache<Long, Boolean>(20_000)

    fun isHdr(id: Long): Boolean? = hdrCache.get(id)
    fun setHdr(id: Long, isHdr: Boolean) {
        hdrCache.put(id, isHdr)
    }

    private val depthCache = LruCache<Long, Boolean>(20_000)

    fun isDepth(id: Long): Boolean? = depthCache.get(id)
    fun setDepth(id: Long, isDepth: Boolean) {
        depthCache.put(id, isDepth)
    }
}

fun loadThumbnailSync(context: Context, image: MediaImage, targetSizePx: Int = 320): Bitmap? =
    loadThumbnail(context, image, targetSizePx)

suspend fun prefetchThumbnail(context: Context, image: MediaImage, targetSizePx: Int) {
    if (ThumbnailCache.hasExact(image.id, targetSizePx)) return
    val dispatcher = if (image.isVideo) VideoThumbnailDispatcher else ThumbnailPrefetchDispatcher
    withContext(dispatcher) {
        if (!ThumbnailCache.hasExact(image.id, targetSizePx)) {
            loadThumbnail(context, image, targetSizePx)
        }
    }
}

fun getThumbnailTargetSizePx(columns: Int): Int = when {
    columns >= 6 -> 180
    columns == 5 -> 256
    columns in 3..4 -> 384
    columns == 2 -> 512
    else -> 768
}

fun getThumbnailTargetSizePx(cellSizeDp: Float, density: Float = 2.5f): Int {
    val pixelSize = (cellSizeDp * density).toInt()
    return when {
        pixelSize <= 220 -> 180  // 5-6 columns: super lightweight, fast scroll
        pixelSize <= 380 -> 320  // 3-4 columns: standard crisp grid thumbnail
        pixelSize <= 600 -> 512  // 2 columns: high definition
        else -> 768              // 1 column / tablets: full sharp resolution
    }
}

private fun loadThumbnail(context: Context, image: MediaImage, targetSizePx: Int = 320): Bitmap? {
    val cacheKey = ThumbnailCache.cacheKeyFor(image.id, targetSizePx)
    ThumbnailCache.get(cacheKey)?.let { return it }

    // Fast path: persistent disk thumbnail cache (~0.8ms WebP decode vs ~30-80ms full image decode).
    DiskThumbnailCache.read(context, image, targetSizePx)?.let { diskBmp ->
        diskBmp.prepareToDraw()
        ThumbnailCache.put(cacheKey, diskBmp)
        return diskBmp
    }

    // For .livp (Apple Live Photo zip) files, make sure the inner JPEG has been
    // extracted to a temp cache file before attempting thumbnail creation.
    if (image.path.endsWith(".livp", ignoreCase = true)) {
        val cached = image.livpJpegCacheFile(context)
        if (cached != null && (!cached.exists() || cached.length() == 0L)) {
            // Trigger motion extraction which also writes the JPEG cache file.
            runCatching { com.iris.gallery.decoder.MotionPhotoExtractor.detectMotionPhoto(context, image) }
        }
    }

    val bitmap = try {
        val size = Size(targetSizePx, targetSizePx)
        // For .livp files, use the extracted cache JPEG if available.
        val effectivePath = if (image.path.endsWith(".livp", ignoreCase = true)) {
            val cached = image.livpJpegCacheFile(context)
            if (cached != null && cached.exists() && cached.length() > 0) cached.absolutePath else image.path
        } else image.path
        val isFile = image.uri.scheme == "file" || image.path.startsWith(context.filesDir.absolutePath)
        if (image.isRaw) {
            // Bypass ThumbnailUtils / MediaProvider / ImageDecoder for RAW/DNG files because
            // SkRawCodec frequently ignores EXIF orientation and returns sideways portrait thumbnails.
            com.iris.gallery.decoder.ExifOrientationHelper.decodeWithBitmapFactoryAndExif(
                context = context,
                uri = image.uri,
                path = effectivePath,
                maxDimPx = targetSizePx,
            )
        } else if (isFile) {
            val file = File(effectivePath)
            if (Build.VERSION.SDK_INT >= 29) {
                if (image.isVideo) {
                    android.media.ThumbnailUtils.createVideoThumbnail(file, size, null)
                } else {
                    android.media.ThumbnailUtils.createImageThumbnail(file, size, null)
                }
            } else {
                if (image.isVideo) {
                    @Suppress("DEPRECATION")
                    android.media.ThumbnailUtils.createVideoThumbnail(image.path, MediaStore.Images.Thumbnails.MINI_KIND)
                } else {
                    com.iris.gallery.decoder.ExifOrientationHelper.decodeWithBitmapFactoryAndExif(
                        context = context,
                        uri = image.uri,
                        path = effectivePath,
                        maxDimPx = targetSizePx,
                    )
                }
            }
        } else if (Build.VERSION.SDK_INT >= 29) {
            // System thumbnails are cached and vastly faster than spawning MediaMetadataRetriever
            // for videos or decoding full photos on dense grids. For large image tiles (>= 384px),
            // decode to the exact requested target size instead so tiles stay crisp.
            if (!image.isVideo && targetSizePx >= 384) null
            else context.contentResolver.loadThumbnail(image.uri, size, null)
        } else {
            if (targetSizePx >= 384) {
                null
            } else if (image.isVideo) {
                @Suppress("DEPRECATION")
                MediaStore.Video.Thumbnails.getThumbnail(
                    context.contentResolver, image.id, MediaStore.Video.Thumbnails.MINI_KIND, null,
                )
            } else {
                @Suppress("DEPRECATION")
                MediaStore.Images.Thumbnails.getThumbnail(
                    context.contentResolver, image.id, MediaStore.Images.Thumbnails.MINI_KIND, null,
                )
            }
        }
    } catch (_: Exception) {
        null
    }
    val finalBitmap = bitmap ?: run {
        if (image.mimeType.contains("avif", ignoreCase = true) || image.name.endsWith(".avif", ignoreCase = true)) {
            runCatching {
                val bytes = if (image.uri.scheme == "file" || image.path.startsWith(context.filesDir.absolutePath)) {
                    File(image.path).readBytes()
                } else {
                    context.contentResolver.openInputStream(image.uri)?.use { it.readBytes() }
                }
                if (bytes != null && bytes.isNotEmpty()) {
                    val byteBuffer = ByteBuffer.allocateDirect(bytes.size).apply {
                        put(bytes)
                        flip()
                    }
                    if (org.aomedia.avif.android.AvifDecoder.isAvifImage(byteBuffer)) {
                        val info = org.aomedia.avif.android.AvifDecoder.Info()
                        if (org.aomedia.avif.android.AvifDecoder.getInfo(byteBuffer, bytes.size, info) &&
                            info.width > 0 && info.height > 0
                        ) {
                            // The decoder scales into whatever bitmap it is given, so ask
                            // for the thumbnail size up front instead of a full-size buffer.
                            val scale = minOf(1f, targetSizePx.toFloat() / maxOf(info.width, info.height))
                            val tw = (info.width * scale).toInt().coerceIn(1, info.width)
                            val th = (info.height * scale).toInt().coerceIn(1, info.height)
                            val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                            if (org.aomedia.avif.android.AvifDecoder.decode(byteBuffer, bytes.size, bmp)) {
                                bmp
                            } else {
                                bmp.recycle()
                                null
                            }
                        } else null
                    } else null
                } else null
            }.getOrNull()
        } else if (image.isSvg) {
            runCatching {
                val req = coil3.request.ImageRequest.Builder(context)
                    .data(image.uri)
                    .size(targetSizePx, targetSizePx)
                    .build()
                val res = kotlinx.coroutines.runBlocking {
                    coil3.SingletonImageLoader.get(context).execute(req)
                }
                (res.image as? coil3.BitmapImage)?.bitmap
            }.getOrNull()
        } else if (!image.isVideo && !image.isRaw) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val source = if (image.path.isNotBlank() && File(image.path).exists()) {
                        ImageDecoder.createSource(File(image.path))
                    } else {
                        ImageDecoder.createSource(context.contentResolver, image.uri)
                    }
                    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        // Pick RGB_565 automatically for opaque SDR photos (half RAM, faster GPU upload)
                        // while preserving ARGB_8888 for images with alpha transparency.
                        decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
                        val srcW = info.size.width
                        val srcH = info.size.height
                        val maxDim = maxOf(srcW, srcH)
                        val minDim = minOf(srcW, srcH)
                        if (minDim > 0 && maxDim > targetSizePx) {
                            // Scale to fill the shorter side for ContentScale.Crop while capping
                            // extreme panoramas/long screenshots to 3x targetSizePx so they stay
                            // sharp without spiking bitmap memory.
                            val desiredScale = targetSizePx.toFloat() / minDim.toFloat()
                            val maxDimCap = (targetSizePx * 3).toFloat() / maxDim.toFloat()
                            val scale = minOf(desiredScale, maxDimCap, 1f)
                            if (scale < 0.99f) {
                                val dstW = (srcW * scale).toInt().coerceAtLeast(1)
                                val dstH = (srcH * scale).toInt().coerceAtLeast(1)
                                decoder.setTargetSize(dstW, dstH)
                            }
                        }
                    }
                } else {
                    com.iris.gallery.decoder.ExifOrientationHelper.decodeWithBitmapFactoryAndExif(
                        context = context,
                        uri = image.uri,
                        path = image.path,
                        maxDimPx = targetSizePx,
                    )
                }
            }.getOrNull()
        } else {
            runCatching {
                android.media.MediaMetadataRetriever().use { mmr ->
                    if (image.path.isNotBlank() && File(image.path).exists()) {
                        mmr.setDataSource(image.path)
                    } else {
                        mmr.setDataSource(context, image.uri)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        mmr.getScaledFrameAtTime(
                            -1L,
                            android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            targetSizePx,
                            targetSizePx
                        )
                    } else {
                        mmr.getFrameAtTime(-1L)
                    }
                }
            }.getOrNull()
        }
    }
    var detectedHdr = false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !image.isVideo && !image.isRaw && !image.isGif) {
        if (finalBitmap != null && finalBitmap.hasGainmap()) {
            detectedHdr = true
            ThumbnailCache.setHdr(image.id, true)
        }
    }
    finalBitmap?.prepareToDraw()
    finalBitmap?.let { bmp ->
        ThumbnailCache.put(cacheKey, bmp)
        DiskThumbnailCache.writeAsync(context, image, targetSizePx, bmp, detectedHdr)
    }
    return finalBitmap
}

private val ProbeBufferLocal = object : ThreadLocal<ByteArray>() {
    override fun initialValue(): ByteArray = ByteArray(65536)
}

private val HDR_PATTERNS = arrayOf(
    "http://ns.adobe.com/hdr-gain-map/1.0/".toByteArray(Charsets.US_ASCII),
    "hdrgm:".toByteArray(Charsets.US_ASCII),
    "Item:Semantic=\"GainMap\"".toByteArray(Charsets.US_ASCII),
    "21496-1".toByteArray(Charsets.US_ASCII),
)
private val CONTAINER_DIRECTORY_BYTES = "Container:Directory".toByteArray(Charsets.US_ASCII)
private val GAINMAP_BYTES = "GainMap".toByteArray(Charsets.US_ASCII)
private val DEPTH_PATTERNS = arrayOf(
    "GDepth:".toByteArray(Charsets.US_ASCII),
    "GCamera:SpecialTypeID=\"PORTRAIT_TYPE\"".toByteArray(Charsets.US_ASCII),
)

private fun byteArrayContains(haystack: ByteArray, length: Int, needle: ByteArray): Boolean {
    val needleLen = needle.size
    if (needleLen == 0 || length < needleLen) return false
    val first = needle[0]
    val maxStart = length - needleLen
    var i = 0
    while (i <= maxStart) {
        if (haystack[i] == first) {
            var j = 1
            while (j < needleLen && haystack[i + j] == needle[j]) {
                j++
            }
            if (j == needleLen) return true
        }
        i++
    }
    return false
}

private fun canHaveHdrOrDepthMetadata(image: MediaImage): Boolean {
    val mime = image.mimeType
    if (mime.equals("image/jpeg", ignoreCase = true) ||
        mime.equals("image/jpg", ignoreCase = true) ||
        mime.equals("image/heic", ignoreCase = true) ||
        mime.equals("image/heif", ignoreCase = true)
    ) {
        return true
    }
    val name = image.name
    return name.endsWith(".jpg", ignoreCase = true) ||
        name.endsWith(".jpeg", ignoreCase = true) ||
        name.endsWith(".jpe", ignoreCase = true) ||
        name.endsWith(".heic", ignoreCase = true) ||
        name.endsWith(".heif", ignoreCase = true)
}

private fun probeHdrAndDepthFast(
    context: Context,
    image: MediaImage,
    checkHdr: Boolean,
    checkDepth: Boolean,
): Pair<Boolean, Boolean> {
    if (!checkHdr && !checkDepth) return false to false
    if (!canHaveHdrOrDepthMetadata(image)) return false to false
    return runCatching {
        val stream = if (image.path.isNotBlank() && File(image.path).canRead()) {
            runCatching { FileInputStream(image.path) }.getOrNull()
        } else null
        val finalStream = stream ?: context.contentResolver.openInputStream(image.uri)
        finalStream?.use { input ->
            // XMP metadata for Ultra HDR and Google Depth sits in the first 64 KB of the file.
            // Reuse a per-thread byte buffer and scan ASCII bytes directly with zero String allocation.
            val buffer = ProbeBufferLocal.get() ?: ByteArray(65536)
            var totalRead = 0
            while (totalRead < buffer.size) {
                val read = input.read(buffer, totalRead, buffer.size - totalRead)
                if (read <= 0) break
                totalRead += read
            }
            if (totalRead > 0) {
                val hdr = if (checkHdr) {
                    HDR_PATTERNS.any { byteArrayContains(buffer, totalRead, it) } ||
                        (byteArrayContains(buffer, totalRead, CONTAINER_DIRECTORY_BYTES) &&
                            byteArrayContains(buffer, totalRead, GAINMAP_BYTES))
                } else false
                val depth = if (checkDepth) {
                    DEPTH_PATTERNS.any { byteArrayContains(buffer, totalRead, it) }
                } else false
                hdr to depth
            } else false to false
        } ?: (false to false)
    }.getOrDefault(false to false)
}

@Composable
fun MediaThumbnail(
    image: MediaImage,
    modifier: Modifier = Modifier,
    targetSizePx: Int = 320,
    showVideoDuration: Boolean = true,
    showFormatBadge: Boolean = true,
    isFavorite: Boolean = false,
    animateGifs: Boolean = false,
    isScrubbing: Boolean = false,
    onInvalidMedia: ((MediaImage) -> Unit)? = null,
) {
    val context = LocalContext.current
    val cacheKey = remember(image.id, targetSizePx) { ThumbnailCache.cacheKeyFor(image.id, targetSizePx) }
    val exactCached = remember(cacheKey, image.sizeBytes, image.dateModified) { ThumbnailCache.get(cacheKey) }
    val initialBitmap = remember(cacheKey, image.id, image.sizeBytes, image.dateModified) {
        exactCached ?: ThumbnailCache.findForImage(image.id)
    }
    var bitmap by remember(cacheKey, image.sizeBytes, image.dateModified) { mutableStateOf(initialBitmap) }
    var hasExactBitmap by remember(cacheKey, image.sizeBytes, image.dateModified) { mutableStateOf(exactCached != null) }
    val cachedHdr = remember(image.id) { ThumbnailCache.isHdr(image.id) ?: false }
    var isHdr by remember(image.id) { mutableStateOf(cachedHdr) }
    val cachedDepth = remember(image.id) { ThumbnailCache.isDepth(image.id) ?: false }
    var isDepth by remember(image.id) { mutableStateOf(cachedDepth) }

    if (!hasExactBitmap) {
        LaunchedEffect(cacheKey, image.uri, image.sizeBytes, image.dateModified) {
            val decodeDispatcher = if (image.isVideo) VideoThumbnailDispatcher else ThumbnailDecodeDispatcher
            val loaded = withContext(decodeDispatcher) { loadThumbnail(context, image, targetSizePx) }
            if (loaded != null) {
                bitmap = loaded
                hasExactBitmap = true
            } else {
                val isFreshItem = System.currentTimeMillis() - maxOf(image.dateModified, image.dateAdded) < 60_000L
                val isGhost = if (isFreshItem) {
                    false
                } else withContext(BadgeProbeDispatcher) {
                    val filePath = image.path
                    if (filePath.isNotBlank()) {
                        val volumeMounted = if (filePath.startsWith("/storage/") && !filePath.startsWith("/storage/emulated/")) {
                            val volSegment = filePath.removePrefix("/storage/").substringBefore('/')
                            val volRoot = File("/storage/$volSegment")
                            if (!volRoot.exists() || !volRoot.isDirectory) {
                                false
                            } else {
                                val st = runCatching { android.os.Environment.getExternalStorageState(volRoot) }.getOrNull()
                                st == android.os.Environment.MEDIA_MOUNTED || st == android.os.Environment.MEDIA_MOUNTED_READ_ONLY
                            }
                        } else {
                            true
                        }
                        if (!volumeMounted) {
                            false
                        } else {
                            val file = File(filePath)
                            if (!file.exists()) {
                                if (image.id > 0) {
                                    val canOpen = runCatching {
                                        context.contentResolver.openAssetFileDescriptor(image.uri, "r")?.use { true } ?: false
                                    }.getOrDefault(false)
                                    !canOpen
                                } else {
                                    true
                                }
                            } else {
                                false
                            }
                        }
                    } else if (image.id > 0) {
                        runCatching {
                            context.contentResolver.openAssetFileDescriptor(image.uri, "r")?.use { false } ?: true
                        }.getOrDefault(false)
                    } else {
                        false
                    }
                }
                if (isGhost) {
                    onInvalidMedia?.invoke(image)
                }
            }
        }
    }

    if (showFormatBadge && !isScrubbing && !image.isVideo && !image.isRaw && !image.isGif) {
        val eligible = canHaveHdrOrDepthMetadata(image)
        val wantHdr = eligible && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val wantDepth = eligible && !image.isSvg && !image.isMotionPhoto
        val knownHdr = if (wantHdr) ThumbnailCache.isHdr(image.id) else false
        val knownDepth = if (wantDepth) ThumbnailCache.isDepth(image.id) else false
        if (knownHdr != null && isHdr != knownHdr) isHdr = knownHdr
        if (knownDepth != null && isDepth != knownDepth) isDepth = knownDepth
        val needHdrProbe = wantHdr && knownHdr == null
        val needDepthProbe = wantDepth && knownDepth == null
        if (needHdrProbe || needDepthProbe) {
            LaunchedEffect(image.id, needHdrProbe, needDepthProbe) {
                // Defer metadata disk reads briefly so fast-flung tiles cancel before doing I/O.
                delay(180L)
                val (detectedHdr, detectedDepth) = withContext(BadgeProbeDispatcher) {
                    probeHdrAndDepthFast(context, image, needHdrProbe, needDepthProbe)
                }
                if (needHdrProbe) {
                    ThumbnailCache.setHdr(image.id, detectedHdr)
                    isHdr = detectedHdr
                }
                if (needDepthProbe) {
                    ThumbnailCache.setDepth(image.id, detectedDepth)
                    isDepth = detectedDepth
                }
            }
        }
    }

    val shouldAnimateGif = animateGifs && image.isGif && !isScrubbing
    val imageBitmap = remember(bitmap) { bitmap?.asImageBitmap() }

    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
        imageBitmap?.let {
            Image(
                bitmap = it,
                contentDescription = image.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (shouldAnimateGif) {
            val animatedRequest = remember(image.uri, targetSizePx) {
                coil3.request.ImageRequest.Builder(context)
                    .data(image.uri)
                    .size(targetSizePx.coerceAtLeast(180), targetSizePx.coerceAtLeast(180))
                    .precision(coil3.size.Precision.INEXACT)
                    .build()
            }
            coil3.compose.AsyncImage(
                model = animatedRequest,
                contentDescription = image.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (isFavorite) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(5.dp)
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                    .padding(3.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Favorite,
                    contentDescription = null,
                    tint = Color(0xFFFF3B30),
                    modifier = Modifier.size(11.dp)
                )
            }
        }
        if (image.isVideo && showVideoDuration) {
            Row(
                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
                    .background(Color.Black.copy(alpha = .68f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Filled.PlayArrow, null, tint = Color.White.copy(alpha = .9f),
                    modifier = Modifier.size(10.dp).padding(end = 1.dp)
                )
                Text(
                    formatDuration(image.durationMs), color = Color.White.copy(alpha = .92f), fontWeight = FontWeight.Medium,
                    style = MaterialTheme.typography.labelSmall
                )
            }
        } else if (!image.isVideo && showFormatBadge) {
            val badge = when {
                image.isRaw || image.hasPairedRaw -> "RAW"
                image.isGif -> "GIF"
                image.isSvg -> "SVG"
                image.isPanorama -> "PANO"
                image.isMotionPhoto -> "MOTION"
                isDepth -> "DEPTH"
                isHdr || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && bitmap?.hasGainmap() == true) -> "HDR"
                else -> null
            }
            if (badge != null) {
                Box(
                    modifier = Modifier.align(Alignment.BottomStart).padding(4.dp)
                        .background(Color.Black.copy(alpha = .68f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = badge,
                        color = Color.White.copy(alpha = .92f),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

private fun formatDuration(durationMs: Long): String {
    val totalSeconds = durationMs.coerceAtLeast(0) / 1_000
    val hours = totalSeconds / 3_600
    val minutes = totalSeconds % 3_600 / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
    else "%d:%02d".format(minutes, seconds)
}
