@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.iris.gallery.ui

import android.content.ContentResolver
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import coil3.BitmapImage
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.size.Precision
import com.iris.gallery.R
import com.iris.gallery.data.MediaImage
import com.iris.gallery.data.isGif
import com.iris.gallery.data.isRaw
import com.iris.gallery.data.isSvg
import com.iris.gallery.data.livpJpegCacheFile
import com.iris.gallery.decoder.MotionPhotoExtractor
import com.iris.gallery.decoder.MotionVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

internal fun bottomSystemGestureDeadzonePx(view: android.view.View, minPx: Float): Float {
    val insetBottom = ViewCompat.getRootWindowInsets(view)
        ?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.mandatorySystemGestures())
        ?.bottom?.toFloat() ?: 0f
    return maxOf(insetBottom, minPx)
}

private data class LiveMediaVersion(
    val modifiedMs: Long,
    val sizeBytes: Long,
    val isPending: Boolean,
)

private fun queryLiveMediaVersion(context: android.content.Context, image: MediaImage): LiveMediaVersion? {
    var modMs = 0L
    var sizeBytes = -1L
    var isPending = false

    if (image.uri.scheme == ContentResolver.SCHEME_CONTENT && image.uri.authority == MediaStore.AUTHORITY) {
        val cols = buildList {
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            add(MediaStore.MediaColumns.SIZE)
            if (Build.VERSION.SDK_INT >= 29) {
                add(MediaStore.MediaColumns.IS_PENDING)
            }
        }.toTypedArray()
        runCatching {
            val cursor = if (Build.VERSION.SDK_INT >= 30) {
                context.contentResolver.query(
                    image.uri,
                    cols,
                    android.os.Bundle().apply {
                        putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                    },
                    null,
                )
            } else {
                context.contentResolver.query(image.uri, cols, null, null, null)
            }
            cursor?.use { c ->
                if (c.moveToFirst()) {
                    val modIdx = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    val sizeIdx = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val pendIdx = if (Build.VERSION.SDK_INT >= 29) c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING) else -1
                    if (modIdx >= 0) modMs = c.getLong(modIdx) * 1_000L
                    if (sizeIdx >= 0) sizeBytes = c.getLong(sizeIdx)
                    if (pendIdx >= 0) isPending = c.getInt(pendIdx) != 0
                }
            }
        }
    }

    if (image.path.isNotBlank()) {
        val file = File(image.path)
        if (file.exists()) {
            val diskMod = file.lastModified()
            val diskSize = file.length()
            if (diskMod > 0L) modMs = maxOf(modMs, diskMod)
            if (diskSize > 0L) sizeBytes = diskSize
        }
    }

    if (modMs <= 0L && sizeBytes < 0L && !isPending) return null
    return LiveMediaVersion(modifiedMs = modMs, sizeBytes = sizeBytes, isPending = isPending)
}

@OptIn(UnstableApi::class)
@Composable
internal fun ZoomablePhoto(
    image: MediaImage,
    pairGroupId: Long = image.id,
    active: Boolean = true,
    doubleTapZoomLevel: Float = 2.5f,
    multiStageZoom: Boolean = false,
    pinchToRotate: Boolean = true,
    onTap: () -> Unit,
    onSwipeUp: () -> Unit = {},
    onSwipeDown: () -> Unit = {},
    onDismissDrag: (Float) -> Unit = {},
    onDismissRelease: (Float) -> Unit = {},
    onRotateGestureTriggered: () -> Unit = {},
    onGainmapDetected: (Boolean) -> Unit = {},
    motionVideo: MotionVideo? = null,
    isPlayingMotion: Boolean = false,
    motionExtracting: Boolean = false,
    motionPlayer: Player? = null,
    onPlayMotion: () -> Unit = {},
    depthBitmap: android.graphics.Bitmap? = null,
    depthRendering: Boolean = false,
    onZoomChanged: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val bottomMinDeadzonePx = remember(density) { with(density) { 24.dp.toPx() } }
    val scaleAnim = remember(image.id) { Animatable(1f) }
    val offsetXAnim = remember(image.id) { Animatable(0f) }
    val offsetYAnim = remember(image.id) { Animatable(0f) }
    val rotationAnim = remember(image.id) { Animatable(0f) }
    val decaySpec = remember(density) { splineBasedDecay<Float>(density) }
    val coroutineScope = rememberCoroutineScope()
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var activeFlingJob by remember(image.id) { mutableStateOf<Job?>(null) }

    // Live file/MediaStore revision so photos updated in place by camera post-processing
    // (HDR+, Night Sight, etc.) refresh automatically while open in the viewer.
    var liveRevision by remember(image.id, image.uri) { mutableIntStateOf(0) }
    var lastObservedVersion by remember(image.id, image.uri) {
        mutableStateOf(LiveMediaVersion(image.dateModified, image.sizeBytes, false))
    }

    LaunchedEffect(image.id, image.dateModified, image.sizeBytes) {
        val prev = lastObservedVersion
        if (image.dateModified > prev.modifiedMs || (image.sizeBytes > 0L && image.sizeBytes != prev.sizeBytes)) {
            lastObservedVersion = LiveMediaVersion(
                modifiedMs = maxOf(prev.modifiedMs, image.dateModified),
                sizeBytes = if (image.sizeBytes > 0L) image.sizeBytes else prev.sizeBytes,
                isPending = false,
            )
        }
    }

    LaunchedEffect(image.id) {
        onZoomChanged(false)
    }

    LaunchedEffect(active) {
        if (!active && (scaleAnim.value > 1.01f || offsetXAnim.value != 0f || offsetYAnim.value != 0f || rotationAnim.value != 0f)) {
            activeFlingJob?.cancel()
            activeFlingJob = null
            offsetXAnim.updateBounds(null, null)
            offsetYAnim.updateBounds(null, null)
            scaleAnim.snapTo(1f)
            offsetXAnim.snapTo(0f)
            offsetYAnim.snapTo(0f)
            rotationAnim.snapTo(0f)
            onZoomChanged(false)
        }
    }

    // Watch the open photo's URI & disk stat for camera post-processing overwrites.
    DisposableEffect(active, image.id, image.uri, image.path) {
        if (!active || image.uri.scheme != ContentResolver.SCHEME_CONTENT) {
            onDispose { }
        } else {
            var checkJob: Job? = null
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    checkJob?.cancel()
                    checkJob = coroutineScope.launch {
                        // Small debounce so rapid multi-step commits settle before re-decoding.
                        delay(200L)
                        val latest = withContext(Dispatchers.IO) { queryLiveMediaVersion(context, image) } ?: return@launch
                        if (latest.isPending || latest.sizeBytes == 0L) return@launch
                        val prev = lastObservedVersion
                        val changed = (latest.sizeBytes > 0L && latest.sizeBytes != prev.sizeBytes) ||
                            (latest.modifiedMs > 0L && latest.modifiedMs != prev.modifiedMs) ||
                            prev.isPending
                        if (changed) {
                            lastObservedVersion = latest
                            ThumbnailCache.remove(image.id)
                            liveRevision++
                        }
                    }
                }
            }
            val registered = runCatching {
                context.contentResolver.registerContentObserver(image.uri, false, observer)
                true
            }.getOrDefault(false)
            onDispose {
                checkJob?.cancel()
                if (registered) {
                    runCatching { context.contentResolver.unregisterContentObserver(observer) }
                }
            }
        }
    }

    // Some OEM cameras overwrite a freshly captured file in place without sending a second
    // MediaStore notification on the exact item URI. Gently probe very recent shots (< 90s old)
    // a few times after opening so post-processed photos update without reopening the app.
    LaunchedEffect(active, image.id, image.uri, image.path) {
        if (!active) return@LaunchedEffect
        val latestTimestamp = maxOf(image.dateModified, image.dateAdded, image.dateTaken)
        val initial = withContext(Dispatchers.IO) { queryLiveMediaVersion(context, image) }
        if (initial != null) {
            val prev = lastObservedVersion
            if (!initial.isPending && initial.sizeBytes > 0L &&
                ((prev.sizeBytes > 0L && initial.sizeBytes != prev.sizeBytes) ||
                    (prev.modifiedMs > 0L && initial.modifiedMs != prev.modifiedMs))
            ) {
                lastObservedVersion = initial
                ThumbnailCache.remove(image.id)
                liveRevision++
            } else {
                lastObservedVersion = initial
            }
        }
        val ageMs = System.currentTimeMillis() - latestTimestamp
        val shouldPollFresh = initial?.isPending == true || (latestTimestamp > 0L && ageMs in -60_000L..90_000L)
        if (!shouldPollFresh) return@LaunchedEffect
        val intervals = longArrayOf(600L, 1_000L, 1_500L, 2_000L, 3_000L, 4_000L)
        for (waitMs in intervals) {
            delay(waitMs)
            val polled = withContext(Dispatchers.IO) { queryLiveMediaVersion(context, image) } ?: continue
            if (polled.isPending) {
                lastObservedVersion = polled
                continue
            }
            if (polled.sizeBytes == 0L) continue
            val prev = lastObservedVersion
            val changed = prev.isPending ||
                (polled.sizeBytes > 0L && polled.sizeBytes != prev.sizeBytes) ||
                (polled.modifiedMs > 0L && polled.modifiedMs != prev.modifiedMs)
            if (changed) {
                lastObservedVersion = polled
                ThumbnailCache.remove(image.id)
                liveRevision++
            }
        }
    }

    // Instant zero-delay preview from memory cache while full image decodes.
    // Key lastThumb on pairGroupId so thumbnails carry over only when toggling between
    // paired JPG/RAW variants of the same shot and never leak onto unrelated photos.
    var lastThumb by remember(pairGroupId) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var cachedThumb by remember(image.id) {
        val hit = ThumbnailCache.findForImage(image.id)
        if (hit != null) lastThumb = hit
        mutableStateOf(hit ?: lastThumb)
    }
    LaunchedEffect(image.id, image.uri, image.dateModified, image.sizeBytes, liveRevision) {
        val hit = ThumbnailCache.findForImage(image.id)
        if (hit != null) {
            cachedThumb = hit
            lastThumb = hit
        } else {
            val thumb = withContext(Dispatchers.IO) { loadThumbnailSync(context, image, 512) }
            if (thumb != null) {
                cachedThumb = thumb
                lastThumb = thumb
            }
        }
    }
    val thumbPainter = remember(cachedThumb) {
        cachedThumb?.let { BitmapPainter(it.asImageBitmap()) }
    }

    // For Apple Live Photo .livp (zip) files, the still JPEG lives inside the archive.
    // Extract it to a temp cache file and use that URI for Coil so the image displays.
    val livpJpeg = remember(image.id, image.path) { image.livpJpegCacheFile(context) }
    LaunchedEffect(image.id, image.path) {
        if (livpJpeg != null && (!livpJpeg.exists() || livpJpeg.length() == 0L)) {
            withContext(Dispatchers.IO) {
                // Force motion extraction which also writes the JPEG cache file.
                MotionPhotoExtractor.detectMotionPhoto(context, image)
            }
        }
    }
    val displayUri = remember(image.id, image.uri, livpJpeg?.length()) {
        val cachedJpeg = livpJpeg
        if (cachedJpeg != null && cachedJpeg.exists() && cachedJpeg.length() > 0) {
            Uri.fromFile(cachedJpeg)
        } else image.uri
    }

    val contentVersionKey = remember(
        image.dateModified,
        image.sizeBytes,
        image.width,
        image.height,
        image.orientation,
        liveRevision,
    ) {
        "${image.dateModified}_${image.sizeBytes}_${image.width}x${image.height}_${image.orientation}_r$liveRevision"
    }

    val imageRequest: ImageRequest = remember(image.id, displayUri, contentVersionKey) {
        val reqBuilder = ImageRequest.Builder(context).data(displayUri)
        if (image.isSvg) {
            val metrics = context.resources.displayMetrics
            val maxScreen = maxOf(metrics.widthPixels, metrics.heightPixels, 2560)
            val targetDim = maxOf(maxScreen, 2880).coerceAtMost(3840)
            reqBuilder.size(targetDim, targetDim)
                .precision(Precision.INEXACT)
                .memoryCacheKey("viewer_svg_${displayUri}_${contentVersionKey}_${targetDim}")
                .diskCacheKey("viewer_svg_${displayUri}_${contentVersionKey}_${targetDim}")
        } else {
            val targetSize = viewerImageSize(context, image)
            reqBuilder.size(targetSize)
                .precision(Precision.INEXACT)
                .memoryCacheKey("viewer_${displayUri}_${contentVersionKey}_${targetSize}")
                .diskCacheKey("viewer_${displayUri}_${contentVersionKey}_${targetSize}")
        }
        reqBuilder.build()
    }
    val painter = rememberAsyncImagePainter(model = imageRequest)
    val painterState by painter.state.collectAsState()
    val fullImageLoaded = painterState is AsyncImagePainter.State.Success

    // Hold the last successfully loaded bitmap for this image id so an in-place
    // camera post-processing refresh swaps seamlessly without flashing black or blurry.
    var previousLoadedBitmap by remember(image.id) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(painterState) {
        val success = painterState as? AsyncImagePainter.State.Success
        val bmp = (success?.result?.image as? BitmapImage)?.bitmap
        if (bmp != null && !bmp.isRecycled) {
            previousLoadedBitmap = bmp.asImageBitmap()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && bmp.hasGainmap()) {
                onGainmapDetected(true)
            }
        }
    }

    // High-resolution viewport tile decoder (BitmapRegionDecoder) for long scrolling
    // screenshots and large high-MP photos when zoomed in.
    val canUseRegionDecoder = remember(image.id, image.mimeType, image.name, image.path, image.isVideo) {
        !image.isVideo &&
            !image.isSvg &&
            !image.isGif &&
            !image.isRaw &&
            !image.mimeType.contains("avif", ignoreCase = true) &&
            !image.name.endsWith(".avif", ignoreCase = true) &&
            !image.path.endsWith(".livp", ignoreCase = true)
    }
    var regionDecoder by remember(image.id, displayUri, contentVersionKey) {
        mutableStateOf<ViewerRegionDecoderHolder?>(null)
    }
    var regionDecoderUnavailable by remember(image.id, displayUri, contentVersionKey) {
        mutableStateOf(false)
    }
    var activeRegionTile by remember(image.id, displayUri, contentVersionKey) {
        mutableStateOf<DecodedRegionTile?>(null)
    }
    DisposableEffect(regionDecoder) {
        val holder = regionDecoder
        onDispose { holder?.close() }
    }

    // When a depth-blended preview is available, display it instead of the raw image.
    val depthPainter = remember(depthBitmap) {
        depthBitmap?.let { BitmapPainter(it.asImageBitmap()) }
    }

    fun computeImageMetrics(): Triple<Float, Float, Float> {
        val intrinsic = painter.intrinsicSize
        val hasIntrinsic = intrinsic.isSpecified && intrinsic.width > 0f && intrinsic.height > 0f
        val thumbIntrinsic = thumbPainter?.intrinsicSize
        val hasThumbIntrinsic = thumbIntrinsic != null && thumbIntrinsic.isSpecified && thumbIntrinsic.width > 0f && thumbIntrinsic.height > 0f
        val quarterTurn = ((image.orientation % 360) + 360) % 360 in setOf(90, 270)
        val orientedFallbackW = if (quarterTurn) image.height else image.width
        val orientedFallbackH = if (quarterTurn) image.width else image.height
        val decoderHolder = regionDecoder
        val imgWidth = when {
            hasIntrinsic -> intrinsic.width
            decoderHolder != null && decoderHolder.displayWidth > 0 -> decoderHolder.displayWidth.toFloat()
            hasThumbIntrinsic -> thumbIntrinsic!!.width
            orientedFallbackW > 0 -> orientedFallbackW.toFloat()
            else -> 1080f
        }
        val imgHeight = when {
            hasIntrinsic -> intrinsic.height
            decoderHolder != null && decoderHolder.displayHeight > 0 -> decoderHolder.displayHeight.toFloat()
            hasThumbIntrinsic -> thumbIntrinsic!!.height
            orientedFallbackH > 0 -> orientedFallbackH.toFloat()
            else -> 1080f
        }
        // True source pixel width (not the downsampled Coil bitmap width) so 1:1 double-tap
        // zoom on scrolling screenshots and high-MP photos reaches actual native resolution.
        val sourceWidth = when {
            decoderHolder != null && decoderHolder.displayWidth > 0 -> decoderHolder.displayWidth.toFloat()
            orientedFallbackW > 0 -> maxOf(orientedFallbackW.toFloat(), imgWidth)
            else -> imgWidth
        }
        val imageAspect = imgWidth / imgHeight
        val containerAspect = containerSize.width.toFloat() / containerSize.height.coerceAtLeast(1)
        val displayedWidth: Float
        val displayedHeight: Float
        if (imageAspect > containerAspect) {
            displayedWidth = containerSize.width.toFloat()
            displayedHeight = displayedWidth / imageAspect
        } else {
            displayedHeight = containerSize.height.toFloat()
            displayedWidth = displayedHeight * imageAspect
        }
        return Triple(displayedWidth, displayedHeight, sourceWidth)
    }

    fun maxOffsetBounds(atScale: Float): Pair<Float, Float> {
        if (atScale <= 1f || containerSize == IntSize.Zero) return 0f to 0f
        val (displayedWidth, displayedHeight, _) = computeImageMetrics()
        val maxX = (displayedWidth * atScale - containerSize.width).coerceAtLeast(0f) / 2f
        val maxY = (displayedHeight * atScale - containerSize.height).coerceAtLeast(0f) / 2f
        return maxX to maxY
    }

    fun maxZoomScale(): Float {
        if (containerSize == IntSize.Zero) return 50f
        val (displayedWidth, _, sourceWidth) = computeImageMetrics()
        val oneToOne = (sourceWidth / displayedWidth.coerceAtLeast(1f)).coerceAtLeast(1f)
        return maxOf(50f, oneToOne * 3f).coerceAtMost(150f)
    }

    fun clampOffset(candidate: Offset, atScale: Float): Offset {
        if (atScale <= 1f || containerSize == IntSize.Zero || candidate.x.isNaN() || candidate.y.isNaN()) return Offset.Zero
        val (maxX, maxY) = maxOffsetBounds(atScale)
        val clampedX = candidate.x.coerceIn(-maxX, maxX)
        val clampedY = candidate.y.coerceIn(-maxY, maxY)
        if (clampedX.isNaN() || clampedY.isNaN()) return Offset.Zero
        return Offset(clampedX, clampedY)
    }

    // Lazily decode crisp viewport regions via BitmapRegionDecoder whenever zoomed in on a
    // photo or long scrolling screenshot whose native resolution exceeds the Coil bitmap.
    LaunchedEffect(
        active,
        canUseRegionDecoder,
        image.id,
        displayUri,
        contentVersionKey,
        containerSize,
        fullImageLoaded,
        depthPainter,
        isPlayingMotion,
    ) {
        if (!active || !canUseRegionDecoder || containerSize == IntSize.Zero || depthPainter != null || isPlayingMotion) {
            activeRegionTile = null
            return@LaunchedEffect
        }
        data class ViewportSnapshot(
            val scale: Float,
            val offsetX: Float,
            val offsetY: Float,
            val rotation: Float,
        )
        snapshotFlow {
            ViewportSnapshot(
                scale = scaleAnim.value,
                offsetX = offsetXAnim.value,
                offsetY = offsetYAnim.value,
                rotation = rotationAnim.value,
            )
        }.collectLatest { vp ->
            val rotMod = abs(((vp.rotation % 360f) + 360f) % 360f)
            val isUnrotated = rotMod < 0.5f || rotMod > 359.5f
            if (vp.scale <= 1.04f || !isUnrotated) {
                if (activeRegionTile != null) activeRegionTile = null
                return@collectLatest
            }
            if (regionDecoderUnavailable) return@collectLatest

            val (displayedWidth, displayedHeight, _) = computeImageMetrics()
            if (displayedWidth <= 1f || displayedHeight <= 1f) return@collectLatest

            val decodedIntrinsic = painter.intrinsicSize
            val decodedW = if (decodedIntrinsic.isSpecified && decodedIntrinsic.width > 0f) decodedIntrinsic.width else 0f
            val decodedH = if (decodedIntrinsic.isSpecified && decodedIntrinsic.height > 0f) decodedIntrinsic.height else 0f

            val quarterTurn = ((image.orientation % 360) + 360) % 360 in setOf(90, 270)
            val metaW = if (quarterTurn) image.height else image.width
            val metaH = if (quarterTurn) image.width else image.height
            val mightNeedRegion = regionDecoder != null ||
                metaW <= 0 || metaH <= 0 ||
                (decodedW > 0f && metaW > decodedW * 1.12f) ||
                (decodedH > 0f && metaH > decodedH * 1.12f)
            if (!mightNeedRegion) return@collectLatest

            val cw = containerSize.width.toFloat()
            val ch = containerSize.height.toFloat()
            val cx = cw / 2f
            val cy = ch / 2f
            val fitLeft = (cw - displayedWidth) / 2f
            val fitTop = (ch - displayedHeight) / 2f

            val ixMin = ((0f - vp.offsetX - cx) / vp.scale) + cx - fitLeft
            val ixMax = ((cw - vp.offsetX - cx) / vp.scale) + cx - fitLeft
            val iyMin = ((0f - vp.offsetY - cy) / vp.scale) + cy - fitTop
            val iyMax = ((ch - vp.offsetY - cy) / vp.scale) + cy - fitTop

            val visU0 = (ixMin / displayedWidth).coerceIn(0f, 1f)
            val visU1 = (ixMax / displayedWidth).coerceIn(0f, 1f)
            val visV0 = (iyMin / displayedHeight).coerceIn(0f, 1f)
            val visV1 = (iyMax / displayedHeight).coerceIn(0f, 1f)
            if (visU1 - visU0 <= 0.0005f || visV1 - visV0 <= 0.0005f) return@collectLatest

            val screenVisW = ((visU1 - visU0) * displayedWidth * vp.scale).coerceAtLeast(1f)
            val screenVisH = ((visV1 - visV0) * displayedHeight * vp.scale).coerceAtLeast(1f)

            // Skip re-decoding if the existing tile already covers the visible viewport
            // at an appropriate sample density.
            val currentTile = activeRegionTile
            val holderForCheck = regionDecoder
            if (currentTile != null && holderForCheck != null) {
                val coversViewport = currentTile.left <= visU0 + 0.002f &&
                    currentTile.right >= visU1 - 0.002f &&
                    currentTile.top <= visV0 + 0.002f &&
                    currentTile.bottom >= visV1 - 0.002f
                val visSrcW = (visU1 - visU0) * holderForCheck.displayWidth
                val visSrcH = (visV1 - visV0) * holderForCheck.displayHeight
                val tileDensityW = visSrcW / currentTile.sampleSize.coerceAtLeast(1)
                val tileDensityH = visSrcH / currentTile.sampleSize.coerceAtLeast(1)
                val crispEnough = currentTile.sampleSize == 1 ||
                    (tileDensityW >= screenVisW * 0.90f && tileDensityH >= screenVisH * 0.90f)
                val notOverSampled = currentTile.sampleSize >= 1 &&
                    tileDensityW <= screenVisW * 2.6f && tileDensityH <= screenVisH * 2.6f
                if (coversViewport && crispEnough && notOverSampled) {
                    return@collectLatest
                }
            }

            // Short debounce so fast pinches/flings coalesce cleanly without redundant decodes.
            delay(if (currentTile == null) 35L else 70L)

            val holder = regionDecoder ?: withContext(Dispatchers.IO) {
                ViewerRegionDecoderHolder.open(context, displayUri, image.path)
            }.also { opened ->
                if (opened == null) {
                    regionDecoderUnavailable = true
                } else {
                    regionDecoder = opened
                }
            } ?: return@collectLatest

            // If the source image isn't meaningfully larger than the Coil-decoded bitmap,
            // no region overlay is needed.
            if (decodedW > 0f && decodedH > 0f &&
                holder.displayWidth <= decodedW * 1.12f &&
                holder.displayHeight <= decodedH * 1.12f
            ) {
                regionDecoderUnavailable = true
                activeRegionTile = null
                return@collectLatest
            }

            // Expand by 14% on each side so small pans stay crisp before needing a new decode,
            // while keeping tall scrolling screenshots within 4096px at full native sampleSize=1.
            val spanU = visU1 - visU0
            val spanV = visV1 - visV0
            val padU = spanU * 0.14f
            val padV = spanV * 0.14f
            val reqU0 = (visU0 - padU).coerceIn(0f, 1f)
            val reqU1 = (visU1 + padU).coerceIn(0f, 1f)
            val reqV0 = (visV0 - padV).coerceIn(0f, 1f)
            val reqV1 = (visV1 + padV).coerceIn(0f, 1f)

            val targetW = (screenVisW * (reqU1 - reqU0) / spanU.coerceAtLeast(0.001f)).toInt().coerceIn(256, 4096)
            val targetH = (screenVisH * (reqV1 - reqV0) / spanV.coerceAtLeast(0.001f)).toInt().coerceIn(256, 4096)

            val decoded = withContext(Dispatchers.IO) {
                holder.decodeNormalizedRegion(reqU0, reqV0, reqU1, reqV1, targetW, targetH)
            }
            if (decoded != null) {
                activeRegionTile = decoded
            }
        }
    }

    Box(Modifier.fillMaxSize().clipToBounds()) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { containerSize = it }
                .pointerInput(image.id, doubleTapZoomLevel, multiStageZoom) {
                    detectTapGestures(
                        onTap = { onTap() },
                        onDoubleTap = { tapPos ->
                            coroutineScope.launch {
                                activeFlingJob?.cancel()
                                activeFlingJob = null
                                offsetXAnim.updateBounds(null, null)
                                offsetYAnim.updateBounds(null, null)

                                val (displayedWidth, displayedHeight, sourceWidth) = computeImageMetrics()
                                val containerWidth = containerSize.width.toFloat()
                                val containerHeight = containerSize.height.toFloat()
                                val limitScale = maxZoomScale()
                                val fillScale = maxOf(
                                    containerWidth / displayedWidth.coerceAtLeast(1f),
                                    containerHeight / displayedHeight.coerceAtLeast(1f)
                                ).coerceIn(1f, limitScale)
                                val oneToOneScale = if (image.isSvg) {
                                    2.5f
                                } else {
                                    (sourceWidth / displayedWidth.coerceAtLeast(1f)).coerceIn(1f, limitScale)
                                }
                                val configuredScale = when {
                                    doubleTapZoomLevel == -1.0f -> oneToOneScale
                                    doubleTapZoomLevel > 1f -> doubleTapZoomLevel
                                    else -> oneToOneScale
                                }
                                // Use the animation target so quick repeated taps advance
                                // through the stages instead of re-triggering the same one.
                                val targetScale = nextDoubleTapScale(
                                    currentScale = scaleAnim.targetValue,
                                    fillScale = fillScale,
                                    oneToOneScale = oneToOneScale,
                                    configuredScale = configuredScale,
                                    multiStage = multiStageZoom,
                                )
                                val currentScale = scaleAnim.value.coerceAtLeast(0.01f)
                                val currentOffset = Offset(offsetXAnim.value, offsetYAnim.value)
                                if (targetScale <= 1.001f) {
                                    launch { scaleAnim.animateTo(1f, tween(260, easing = FastOutSlowInEasing)) }
                                    launch { offsetXAnim.animateTo(0f, tween(260, easing = FastOutSlowInEasing)) }
                                    launch { offsetYAnim.animateTo(0f, tween(260, easing = FastOutSlowInEasing)) }
                                    launch { rotationAnim.animateTo(0f, tween(260, easing = FastOutSlowInEasing)) }
                                    onZoomChanged(false)
                                } else {
                                    val center = Offset(containerWidth / 2f, containerHeight / 2f)
                                    val z = targetScale / currentScale
                                    val targetOffset = clampOffset(
                                        currentOffset + (tapPos - center - currentOffset) * (1f - z),
                                        targetScale
                                    )
                                    launch { scaleAnim.animateTo(targetScale, tween(260, easing = FastOutSlowInEasing)) }
                                    launch { offsetXAnim.animateTo(targetOffset.x, tween(260, easing = FastOutSlowInEasing)) }
                                    launch { offsetYAnim.animateTo(targetOffset.y, tween(260, easing = FastOutSlowInEasing)) }
                                    if (abs(rotationAnim.value) > 1f) {
                                        launch { rotationAnim.animateTo(0f, tween(260, easing = FastOutSlowInEasing)) }
                                    }
                                    onZoomChanged(true)
                                }
                            }
                        },
                    )
                }
                .pointerInput(image.id, pinchToRotate) {
                    val touchSlop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (down.position.y >= size.height - bottomSystemGestureDeadzonePx(view, bottomMinDeadzonePx)) {
                            return@awaitEachGesture
                        }

                        // Cancel any in-flight inertial glide immediately when the user touches the image.
                        if (activeFlingJob?.isActive == true) {
                            activeFlingJob?.cancel()
                            activeFlingJob = null
                        }

                        var gestureScale = scaleAnim.value
                        var gestureOffsetX = offsetXAnim.value
                        var gestureOffsetY = offsetYAnim.value
                        var totalDragY = 0f
                        var totalDragX = 0f
                        var singleFingerPanDistance = 0f
                        var panStarted = false
                        var hadMultiTouch = false
                        var totalRotation = rotationAnim.value
                        var accumulatedAngleDelta = 0f
                        var isRotating = false
                        var isSwipeUpDetected = false
                        var isDismissDragging = false
                        var lastDragTime = SystemClock.uptimeMillis()
                        var lastDragY = 0f
                        var releaseVelocityY = 0f
                        var snapJob: Job? = null
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, down.position)

                        do {
                            val event = awaitPointerEvent()
                            val pressedChanges = event.changes.filter { it.pressed }
                            val pointersDown = pressedChanges.size
                            if (pointersDown >= 2) {
                                hadMultiTouch = true
                            }
                            if (pointersDown == 1 && gestureScale > 1.01f) {
                                val primary = pressedChanges.first()
                                velocityTracker.addPosition(primary.uptimeMillis, primary.position)
                                if (!panStarted) {
                                    val panChange = event.calculatePan()
                                    singleFingerPanDistance += panChange.getDistance()
                                    if (singleFingerPanDistance >= touchSlop * 0.6f) {
                                        panStarted = true
                                    }
                                }
                            } else if (pointersDown >= 2) {
                                velocityTracker.resetTracking()
                            }
                            if (pointersDown >= 2 || (pointersDown == 1 && gestureScale > 1.01f && panStarted)) {
                                if (isDismissDragging) {
                                    isDismissDragging = false
                                    onDismissRelease(0f)
                                }

                                val zoomChange = event.calculateZoom()
                                val panChange = event.calculatePan()
                                val rotationChange = if (pointersDown >= 2 && pinchToRotate) event.calculateRotation() else 0f

                                val validZoom = if (!zoomChange.isNaN() && zoomChange > 0f) zoomChange else 1f
                                val validPan = if (panChange.isSpecified && !panChange.x.isNaN() && !panChange.y.isNaN()) panChange else Offset.Zero

                                val limitScale = maxZoomScale()
                                val calculatedScale = (gestureScale * validZoom).coerceIn(1f, limitScale)
                                val nextScale = if (calculatedScale < 1.02f) 1f else calculatedScale
                                val currentOffset = Offset(gestureOffsetX, gestureOffsetY)
                                val nextOffset = if (pointersDown >= 2 && containerSize != IntSize.Zero) {
                                    val centroid = event.calculateCentroid(useCurrent = true)
                                    if (centroid.isSpecified && !centroid.x.isNaN() && !centroid.y.isNaN()) {
                                        val center = Offset(containerSize.width / 2f, containerSize.height / 2f)
                                        val effectiveZoom = nextScale / gestureScale.coerceAtLeast(0.01f)
                                        val focalOffset = (currentOffset + validPan) + (centroid - center - currentOffset) * (1f - effectiveZoom)
                                        clampOffset(focalOffset, nextScale)
                                    } else {
                                        clampOffset(currentOffset + validPan, nextScale)
                                    }
                                } else {
                                    clampOffset(currentOffset + validPan, nextScale)
                                }

                                gestureScale = nextScale
                                gestureOffsetX = nextOffset.x
                                gestureOffsetY = nextOffset.y

                                if (pinchToRotate && pointersDown >= 2 && !rotationChange.isNaN()) {
                                    accumulatedAngleDelta += rotationChange
                                    if (!isRotating && abs(accumulatedAngleDelta) >= 20f) {
                                        isRotating = true
                                        onRotateGestureTriggered()
                                    }
                                    if (isRotating) {
                                        totalRotation += rotationChange
                                    }
                                }

                                val snapScale = gestureScale
                                val snapX = gestureOffsetX
                                val snapY = gestureOffsetY
                                val snapRot = if (isRotating) totalRotation else null
                                snapJob?.cancel()
                                snapJob = coroutineScope.launch {
                                    offsetXAnim.updateBounds(null, null)
                                    offsetYAnim.updateBounds(null, null)
                                    scaleAnim.snapTo(snapScale)
                                    offsetXAnim.snapTo(snapX)
                                    offsetYAnim.snapTo(snapY)
                                    if (snapRot != null) {
                                        rotationAnim.snapTo(snapRot)
                                    }
                                }
                                onZoomChanged(snapScale > 1.01f || (isRotating && abs(totalRotation % 360f) > 5f))
                                event.changes.forEach { it.consume() }
                            } else if (pointersDown == 1 && gestureScale <= 1.02f && !isRotating && !hadMultiTouch) {
                                val panChange = event.calculatePan()
                                totalDragY += panChange.y
                                totalDragX += panChange.x
                                val now = SystemClock.uptimeMillis()
                                val dt = (now - lastDragTime).coerceAtLeast(1)
                                releaseVelocityY = (totalDragY - lastDragY) / (dt / 1000f)
                                lastDragTime = now
                                lastDragY = totalDragY

                                if (!isSwipeUpDetected && !isDismissDragging && totalDragY < -75f && abs(totalDragY) > abs(totalDragX) * 1.5f) {
                                    isSwipeUpDetected = true
                                    event.changes.forEach { it.consume() }
                                    onSwipeUp()
                                } else if (!isSwipeUpDetected) {
                                    if (!isDismissDragging && totalDragY > 15f && totalDragY > abs(totalDragX) * 1.3f) {
                                        isDismissDragging = true
                                    }
                                    if (isDismissDragging) {
                                        event.changes.forEach { it.consume() }
                                        onDismissDrag(panChange.y)
                                    }
                                }
                            }
                        } while (event.changes.any { it.pressed })

                        if (isDismissDragging) {
                            onDismissRelease(releaseVelocityY)
                        }

                        // Smooth inertial fling deceleration when lifting a finger after panning a zoomed image.
                        if (panStarted && !hadMultiTouch && gestureScale > 1.01f && !isRotating) {
                            val velocity = velocityTracker.calculateVelocity()
                            val vx = velocity.x.takeIf { it.isFinite() } ?: 0f
                            val vy = velocity.y.takeIf { it.isFinite() } ?: 0f
                            if (hypot(vx, vy) > 140f) {
                                val (maxX, maxY) = maxOffsetBounds(gestureScale)
                                val startX = gestureOffsetX.coerceIn(-maxX, maxX)
                                val startY = gestureOffsetY.coerceIn(-maxY, maxY)
                                activeFlingJob?.cancel()
                                activeFlingJob = coroutineScope.launch {
                                    try {
                                        snapJob?.join()
                                        offsetXAnim.updateBounds(null, null)
                                        offsetYAnim.updateBounds(null, null)
                                        offsetXAnim.snapTo(startX)
                                        offsetYAnim.snapTo(startY)
                                        val jobX = if (maxX > 0f && abs(vx) > 50f) {
                                            launch {
                                                offsetXAnim.updateBounds(-maxX, maxX)
                                                try {
                                                    offsetXAnim.animateDecay(vx, decaySpec)
                                                } finally {
                                                    offsetXAnim.updateBounds(null, null)
                                                }
                                            }
                                        } else null
                                        val jobY = if (maxY > 0f && abs(vy) > 50f) {
                                            launch {
                                                offsetYAnim.updateBounds(-maxY, maxY)
                                                try {
                                                    offsetYAnim.animateDecay(vy, decaySpec)
                                                } finally {
                                                    offsetYAnim.updateBounds(null, null)
                                                }
                                            }
                                        } else null
                                        jobX?.join()
                                        jobY?.join()
                                    } finally {
                                        offsetXAnim.updateBounds(null, null)
                                        offsetYAnim.updateBounds(null, null)
                                    }
                                }
                            }
                        }

                        // When gesture ends, snap rotation to nearest 90° angle if rotated
                        if (isRotating) {
                            val targetAngle = kotlin.math.round(totalRotation / 90f) * 90f
                            val delta = ((targetAngle - totalRotation + 540f) % 360f) - 180f
                            val snapTarget = totalRotation + delta
                            coroutineScope.launch {
                                snapJob?.join()
                                rotationAnim.animateTo(
                                    targetValue = snapTarget,
                                    animationSpec = spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)
                                )
                                onZoomChanged(scaleAnim.value > 1.01f || abs(snapTarget % 360f) > 2f)
                            }
                        }
                    }
                },
        ) {
            val scale = scaleAnim.value
            val offsetX = offsetXAnim.value
            val offsetY = offsetYAnim.value
            val intrinsic = painter.intrinsicSize
            val hasValidIntrinsic = intrinsic.isSpecified && intrinsic.width > 0f && intrinsic.height > 0f
            val thumbIntrinsic = thumbPainter?.intrinsicSize
            val hasThumbIntrinsic = thumbIntrinsic != null && thumbIntrinsic.isSpecified && thumbIntrinsic.width > 0f && thumbIntrinsic.height > 0f
            val quarterTurn = ((image.orientation % 360) + 360) % 360 in setOf(90, 270)
            val orientedFallbackW = if (quarterTurn) image.height else image.width
            val orientedFallbackH = if (quarterTurn) image.width else image.height
            val decoderHolder = regionDecoder
            val imgWidth = when {
                hasValidIntrinsic -> intrinsic.width
                decoderHolder != null && decoderHolder.displayWidth > 0 -> decoderHolder.displayWidth.toFloat()
                hasThumbIntrinsic -> thumbIntrinsic!!.width
                orientedFallbackW > 0 -> orientedFallbackW.toFloat()
                else -> 1080f
            }
            val imgHeight = when {
                hasValidIntrinsic -> intrinsic.height
                decoderHolder != null && decoderHolder.displayHeight > 0 -> decoderHolder.displayHeight.toFloat()
                hasThumbIntrinsic -> thumbIntrinsic!!.height
                orientedFallbackH > 0 -> orientedFallbackH.toFloat()
                else -> 1080f
            }

            if (imgWidth > 0f && imgHeight > 0f && size.width > 0f && size.height > 0f) {
                val imageAspect = imgWidth / imgHeight
                val canvasAspect = size.width / size.height
                val fitWidth: Float
                val fitHeight: Float
                if (imageAspect > canvasAspect) {
                    fitWidth = size.width
                    fitHeight = fitWidth / imageAspect
                } else {
                    fitHeight = size.height
                    fitWidth = fitHeight * imageAspect
                }
                val left = (size.width - fitWidth) / 2f
                val top = (size.height - fitHeight) / 2f

                withTransform({
                    translate(offsetX, offsetY)
                    scale(scale, scale, pivot = center)
                    rotate(rotationAnim.value, pivot = center)
                    translate(left, top)
                }) {
                    val drawSize = androidx.compose.ui.geometry.Size(fitWidth, fitHeight)
                    if (depthPainter != null) {
                        with(depthPainter) {
                            draw(size = drawSize)
                        }
                    } else if (fullImageLoaded) {
                        with(painter) {
                            draw(size = drawSize)
                        }
                    } else if (previousLoadedBitmap != null) {
                        val prevBmp = previousLoadedBitmap!!
                        withTransform({
                            scale(
                                fitWidth / prevBmp.width.coerceAtLeast(1).toFloat(),
                                fitHeight / prevBmp.height.coerceAtLeast(1).toFloat(),
                                pivot = Offset.Zero,
                            )
                        }) {
                            drawImage(image = prevBmp, filterQuality = FilterQuality.Medium)
                        }
                    } else if (thumbPainter != null) {
                        with(thumbPainter) {
                            draw(size = drawSize)
                        }
                    } else {
                        with(painter) {
                            draw(size = drawSize)
                        }
                    }

                    // Overlay the sharp decoded viewport region on top when zoomed in.
                    val tile = activeRegionTile
                    if (tile != null && depthPainter == null && scale > 1.04f) {
                        val dstLeft = tile.left * fitWidth
                        val dstTop = tile.top * fitHeight
                        val dstW = (tile.right - tile.left) * fitWidth
                        val dstH = (tile.bottom - tile.top) * fitHeight
                        val bmpW = tile.bitmap.width.coerceAtLeast(1).toFloat()
                        val bmpH = tile.bitmap.height.coerceAtLeast(1).toFloat()
                        if (dstW > 0f && dstH > 0f) {
                            withTransform({
                                translate(dstLeft, dstTop)
                                scale(dstW / bmpW, dstH / bmpH, pivot = Offset.Zero)
                            }) {
                                drawImage(image = tile.bitmap, filterQuality = FilterQuality.High)
                            }
                        }
                    }
                }
            }
        }

        // ---- Motion Photo overlays ----
        // In-place looping video player (mute + repeat). The still image acts as poster.
        // Apply the same transform (scale/offset/rotate) as the still image so the video
        // aligns exactly with it and can be zoomed/panned.
        if (isPlayingMotion && motionPlayer != null) {
            val intrinsic = painter.intrinsicSize
            val hasValidIntrinsic = intrinsic.isSpecified && intrinsic.width > 0f && intrinsic.height > 0f
            val thumbIntrinsic = thumbPainter?.intrinsicSize
            val hasThumbIntrinsic = thumbIntrinsic != null && thumbIntrinsic.isSpecified && thumbIntrinsic.width > 0f && thumbIntrinsic.height > 0f
            val quarterTurn = ((image.orientation % 360) + 360) % 360 in setOf(90, 270)
            val orientedFallbackW = if (quarterTurn) image.height else image.width
            val orientedFallbackH = if (quarterTurn) image.width else image.height
            val imgWidth = when {
                hasValidIntrinsic -> intrinsic.width
                hasThumbIntrinsic -> thumbIntrinsic!!.width
                orientedFallbackW > 0 -> orientedFallbackW.toFloat()
                else -> 1080f
            }
            val imgHeight = when {
                hasValidIntrinsic -> intrinsic.height
                hasThumbIntrinsic -> thumbIntrinsic!!.height
                orientedFallbackH > 0 -> orientedFallbackH.toFloat()
                else -> 1080f
            }

            if (imgWidth > 0f && imgHeight > 0f && containerSize.width > 0 && containerSize.height > 0) {
                val imageAspect = imgWidth / imgHeight
                val containerAspect = containerSize.width.toFloat() / containerSize.height.coerceAtLeast(1)
                val fitW: Float
                val fitH: Float
                if (imageAspect > containerAspect) {
                    fitW = containerSize.width.toFloat()
                    fitH = fitW / imageAspect
                } else {
                    fitH = containerSize.height.toFloat()
                    fitW = fitH * imageAspect
                }
                val motionScale = scaleAnim.value
                val motionOffsetX = offsetXAnim.value
                val motionOffsetY = offsetYAnim.value
                val motionRotation = rotationAnim.value
                val leftPx = (containerSize.width - fitW) / 2f
                val topPx = (containerSize.height - fitH) / 2f
                val wDp = with(density) { fitW.toDp() }
                val hDp = with(density) { fitH.toDp() }
                val lDp = with(density) { leftPx.toDp() }
                val tDp = with(density) { topPx.toDp() }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            translationX = motionOffsetX
                            translationY = motionOffsetY
                            scaleX = motionScale
                            scaleY = motionScale
                            rotationZ = motionRotation
                        }
                        .pointerInput(image.id) {
                            detectTapGestures(onTap = { onPlayMotion() })
                        },
                    contentAlignment = Alignment.TopStart,
                ) {
                    AndroidView<PlayerView>(
                        factory = { ctx ->
                            PlayerView(ctx).apply {
                                useController = false
                                resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
                                player = motionPlayer
                                setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                                findViewById<android.view.View>(androidx.media3.ui.R.id.exo_shutter)?.visibility = android.view.View.GONE
                                // Don't capture touch events — let gestures pass through
                                // to the Canvas below for zoom/pan.
                                isClickable = false
                                isFocusable = false
                            }
                        },
                        update = { playerView ->
                            playerView.player = motionPlayer
                            playerView.resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
                        },
                        modifier = Modifier
                            .padding(start = lDp, top = tDp)
                            .size(width = wDp, height = hDp),
                    )
                }
            } else {
                // Fallback: full-screen fit (prevents black screen before intrinsic is known)
                AndroidView<PlayerView>(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            useController = false
                            resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
                            player = motionPlayer
                            setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                            findViewById<android.view.View>(androidx.media3.ui.R.id.exo_shutter)?.visibility = android.view.View.GONE
                            isClickable = false
                            isFocusable = false
                        }
                    },
                    update = { playerView -> playerView.player = motionPlayer },
                    modifier = Modifier.fillMaxSize(),
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(onTap = { onPlayMotion() })
                        }
                )
            }
        }

        // Extraction in progress indicator.
        if (motionExtracting) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    color = Color.White,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(40.dp),
                )
            }
        }

        // Motion play button. Positioned above the bottom control bar / filmstrip
        // so it stays visible even when the viewer is not fullscreen.
        if (motionVideo != null && !isPlayingMotion && !motionExtracting && !image.isSvg && !image.isRaw) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomEnd,
            ) {
                Surface(
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.55f),
                    tonalElevation = 0.dp,
                    modifier = Modifier
                        .navigationBarsPadding()
                        .padding(bottom = 140.dp, end = 20.dp)
                        .size(48.dp)
                        .pointerInput(Unit) {
                            detectTapGestures(onTap = { onPlayMotion() })
                        },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Outlined.PlayArrow,
                            contentDescription = stringResource(R.string.motion_play),
                            tint = Color.White,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }
            }
        }
    }
}
