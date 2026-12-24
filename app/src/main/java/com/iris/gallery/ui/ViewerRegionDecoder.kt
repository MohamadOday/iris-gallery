package com.iris.gallery.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.exifinterface.media.ExifInterface
import com.iris.gallery.decoder.ExifOrientationHelper
import java.io.File
import kotlin.math.ceil
import kotlin.math.floor

internal data class DecodedRegionTile(
    /** Exact normalized [0..1] display bounds covered by [bitmap], in EXIF-oriented space. */
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val sampleSize: Int,
    val bitmap: ImageBitmap,
)

internal fun mapDisplayPointToRaw(
    dx: Float,
    dy: Float,
    orientationTag: Int,
): Pair<Float, Float> = when (orientationTag) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> (1f - dx) to dy
    ExifInterface.ORIENTATION_ROTATE_180 -> (1f - dx) to (1f - dy)
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> dx to (1f - dy)
    ExifInterface.ORIENTATION_TRANSPOSE -> dy to dx
    ExifInterface.ORIENTATION_ROTATE_90 -> dy to (1f - dx)
    ExifInterface.ORIENTATION_TRANSVERSE -> (1f - dy) to (1f - dx)
    ExifInterface.ORIENTATION_ROTATE_270 -> (1f - dy) to dx
    else -> dx to dy
}

internal fun mapRawPointToDisplay(
    rx: Float,
    ry: Float,
    orientationTag: Int,
): Pair<Float, Float> = when (orientationTag) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> (1f - rx) to ry
    ExifInterface.ORIENTATION_ROTATE_180 -> (1f - rx) to (1f - ry)
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> rx to (1f - ry)
    ExifInterface.ORIENTATION_TRANSPOSE -> ry to rx
    ExifInterface.ORIENTATION_ROTATE_90 -> (1f - ry) to rx
    ExifInterface.ORIENTATION_TRANSVERSE -> (1f - ry) to (1f - rx)
    ExifInterface.ORIENTATION_ROTATE_270 -> ry to (1f - rx)
    else -> rx to ry
}

internal class ViewerRegionDecoderHolder private constructor(
    private val decoder: BitmapRegionDecoder,
    val rawWidth: Int,
    val rawHeight: Int,
    val orientationTag: Int,
) {
    private val lock = Any()
    @Volatile
    private var recycled = false

    val displayWidth: Int
        get() = if (ExifOrientationHelper.isQuarterTurn(orientationTag)) rawHeight else rawWidth

    val displayHeight: Int
        get() = if (ExifOrientationHelper.isQuarterTurn(orientationTag)) rawWidth else rawHeight

    fun decodeNormalizedRegion(
        u0: Float,
        v0: Float,
        u1: Float,
        v1: Float,
        targetScreenWidthPx: Int,
        targetScreenHeightPx: Int,
    ): DecodedRegionTile? {
        if (recycled || rawWidth <= 0 || rawHeight <= 0) return null
        val cu0 = u0.coerceIn(0f, 1f)
        val cv0 = v0.coerceIn(0f, 1f)
        val cu1 = u1.coerceIn(0f, 1f)
        val cv1 = v1.coerceIn(0f, 1f)
        if (cu1 - cu0 <= 0.0005f || cv1 - cv0 <= 0.0005f) return null

        val (rxA, ryA) = mapDisplayPointToRaw(cu0, cv0, orientationTag)
        val (rxB, ryB) = mapDisplayPointToRaw(cu1, cv1, orientationTag)

        val rawLeft = floor(minOf(rxA, rxB) * rawWidth).toInt().coerceIn(0, rawWidth - 1)
        val rawTop = floor(minOf(ryA, ryB) * rawHeight).toInt().coerceIn(0, rawHeight - 1)
        val rawRight = ceil(maxOf(rxA, rxB) * rawWidth).toInt().coerceIn(rawLeft + 1, rawWidth)
        val rawBottom = ceil(maxOf(ryA, ryB) * rawHeight).toInt().coerceIn(rawTop + 1, rawHeight)

        val regionRawW = rawRight - rawLeft
        val regionRawH = rawBottom - rawTop
        if (regionRawW <= 0 || regionRawH <= 0) return null

        val quarterTurn = ExifOrientationHelper.isQuarterTurn(orientationTag)
        val regionDisplayW = if (quarterTurn) regionRawH else regionRawW
        val regionDisplayH = if (quarterTurn) regionRawW else regionRawH

        // Target crispness (~1.35x screen pixels) while keeping every tile safely below
        // GPU texture limits (4096px) and OOM thresholds (~32 MB ARGB_8888 max).
        val maxAllowedSide = 4096
        val maxAllowedPixels = 8_000_000L
        val desiredW = minOf((targetScreenWidthPx * 1.35f).toInt().coerceAtLeast(256), maxAllowedSide)
        val desiredH = minOf((targetScreenHeightPx * 1.35f).toInt().coerceAtLeast(256), maxAllowedSide)
        var sampleSize = 1
        while (true) {
            val outW = (regionDisplayW / sampleSize).coerceAtLeast(1)
            val outH = (regionDisplayH / sampleSize).coerceAtLeast(1)
            val exceedsLimits = outW > maxAllowedSide || outH > maxAllowedSide || (outW.toLong() * outH.toLong() > maxAllowedPixels)
            val canDownsampleMore = (regionDisplayW / (sampleSize * 2) >= desiredW && regionDisplayH / (sampleSize * 2) >= desiredH)
            if (exceedsLimits || canDownsampleMore) {
                sampleSize *= 2
            } else {
                break
            }
        }

        val rawBitmap = synchronized(lock) {
            if (recycled) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            runCatching {
                decoder.decodeRegion(Rect(rawLeft, rawTop, rawRight, rawBottom), opts)
            }.getOrNull()
        } ?: return null

        val orientedBitmap = ExifOrientationHelper.applyExifOrientation(rawBitmap, orientationTag)
        orientedBitmap.prepareToDraw()

        // Project exact integer raw bounds back into display space for pixel-accurate alignment.
        val (duA, dvA) = mapRawPointToDisplay(rawLeft.toFloat() / rawWidth, rawTop.toFloat() / rawHeight, orientationTag)
        val (duB, dvB) = mapRawPointToDisplay(rawRight.toFloat() / rawWidth, rawBottom.toFloat() / rawHeight, orientationTag)
        return DecodedRegionTile(
            left = minOf(duA, duB).coerceIn(0f, 1f),
            top = minOf(dvA, dvB).coerceIn(0f, 1f),
            right = maxOf(duA, duB).coerceIn(0f, 1f),
            bottom = maxOf(dvA, dvB).coerceIn(0f, 1f),
            sampleSize = sampleSize,
            bitmap = orientedBitmap.asImageBitmap(),
        )
    }

    fun close() {
        synchronized(lock) {
            if (!recycled) {
                recycled = true
                runCatching { decoder.recycle() }
            }
        }
    }

    companion object {
        fun open(context: Context, uri: Uri, path: String): ViewerRegionDecoderHolder? {
            val readableFile = path.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() && it.canRead() }
            val decoder = runCatching {
                if (readableFile != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        BitmapRegionDecoder.newInstance(readableFile.absolutePath)
                    } else {
                        @Suppress("DEPRECATION")
                        BitmapRegionDecoder.newInstance(readableFile.absolutePath, false)
                    }
                } else {
                    null
                }
            }.getOrNull() ?: runCatching {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        BitmapRegionDecoder.newInstance(pfd)
                    } else {
                        @Suppress("DEPRECATION")
                        BitmapRegionDecoder.newInstance(pfd.fileDescriptor, false)
                    }
                }
            }.getOrNull() ?: runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        BitmapRegionDecoder.newInstance(stream)
                    } else {
                        @Suppress("DEPRECATION")
                        BitmapRegionDecoder.newInstance(stream, false)
                    }
                }
            }.getOrNull() ?: return null

            val rawW = runCatching { decoder.width }.getOrDefault(0)
            val rawH = runCatching { decoder.height }.getOrDefault(0)
            if (rawW <= 0 || rawH <= 0) {
                runCatching { decoder.recycle() }
                return null
            }
            val orientationTag = ExifOrientationHelper.readOrientationTag(context, uri, path)
            return ViewerRegionDecoderHolder(
                decoder = decoder,
                rawWidth = rawW,
                rawHeight = rawH,
                orientationTag = orientationTag,
            )
        }
    }
}
