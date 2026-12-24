@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.iris.gallery.ui

import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.iris.gallery.R
import com.iris.gallery.data.CornerStyle
import com.iris.gallery.data.GridSpacing
import com.iris.gallery.data.MediaImage
import com.iris.gallery.data.PhotoGridLayout
import com.iris.gallery.data.TimelineDateFormat
import com.iris.gallery.data.TimelineDateSource
import com.iris.gallery.data.timelineTimestamp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@Immutable
private data class MosaicTile(
    val image: MediaImage,
    val xOffsetPx: Int,
    val widthPx: Int,
)

@Immutable
private sealed interface MosaicEntry {
    val key: String
    val heightPx: Int

    @Immutable
    data class Header(
        override val key: String,
        val title: String,
        val itemIds: List<Long>,
        val firstMedia: MediaImage?,
        override val heightPx: Int,
    ) : MosaicEntry

    @Immutable
    data class PhotoRow(
        override val key: String,
        val tiles: List<MosaicTile>,
        override val heightPx: Int,
    ) : MosaicEntry
}

private fun effectiveAspectRatio(image: MediaImage): Float {
    val rot = ((image.orientation % 360) + 360) % 360
    val quarterTurn = rot == 90 || rot == 270
    val w = if (quarterTurn) image.height else image.width
    val h = if (quarterTurn) image.width else image.height
    if (w <= 0 || h <= 0) return 1f
    return (w.toFloat() / h.toFloat()).coerceIn(0.55f, 1.85f)
}

private fun bucketThumbnailSizePx(maxDimPx: Int): Int {
    val buckets = intArrayOf(180, 256, 320, 384, 512, 768)
    for (b in buckets) {
        if (maxDimPx <= b) return b
    }
    return 768
}

private fun buildMosaicEntries(
    groups: List<Map.Entry<String, List<MediaImage>>>,
    showTimeline: Boolean,
    availableWidthPx: Int,
    targetRowHeightPx: Int,
    spacingPx: Int,
    headerHeightPx: Int,
    extraRowHeightPx: Int = 0,
): List<MosaicEntry> {
    if (availableWidthPx <= 0 || targetRowHeightPx <= 0) return emptyList()
    val entries = ArrayList<MosaicEntry>()
    val desiredRowHeight = (targetRowHeightPx * 1.12f).roundToInt().coerceAtLeast(64)
    val minRowHeight = (desiredRowHeight * 0.72f).roundToInt().coerceAtLeast(48)
    val maxRowHeight = (desiredRowHeight * 1.32f).roundToInt().coerceAtLeast(minRowHeight)

    for ((groupIdx, group) in groups.withIndex()) {
        if (showTimeline) {
            entries.add(
                MosaicEntry.Header(
                    key = "mheader:$groupIdx:${group.key}",
                    title = group.key,
                    itemIds = group.value.map { it.id },
                    firstMedia = group.value.firstOrNull(),
                    heightPx = headerHeightPx,
                )
            )
        }
        val items = group.value
        var idx = 0
        var rowCounter = 0
        while (idx < items.size) {
            val rowStart = idx
            var sumAr = 0f
            var count = 0
            while (idx < items.size) {
                val ar = effectiveAspectRatio(items[idx])
                val nextSumAr = sumAr + ar
                val nextCount = count + 1
                val nextGaps = spacingPx * (nextCount - 1)
                val projectedWidth = nextSumAr * desiredRowHeight + nextGaps
                if (count > 0 && projectedWidth >= availableWidthPx) {
                    val prevGaps = spacingPx * (count - 1)
                    val hWithout = (availableWidthPx - prevGaps) / sumAr.coerceAtLeast(0.1f)
                    val hWith = (availableWidthPx - nextGaps) / nextSumAr.coerceAtLeast(0.1f)
                    val includeNext = when {
                        hWith < minRowHeight -> false
                        hWithout > maxRowHeight -> true
                        else -> kotlin.math.abs(hWith - desiredRowHeight) < kotlin.math.abs(hWithout - desiredRowHeight)
                    }
                    if (includeNext) {
                        sumAr = nextSumAr
                        count = nextCount
                        idx++
                    }
                    break
                }
                sumAr = nextSumAr
                count = nextCount
                idx++
            }

            val rowImages = items.subList(rowStart, rowStart + count)
            val isLastRowInGroup = idx >= items.size
            val gaps = spacingPx * (count - 1)
            val photoAreaWidth = (availableWidthPx - gaps).coerceAtLeast(count)
            val naturalWidth = sumAr * desiredRowHeight + gaps
            val shouldJustify = !isLastRowInGroup || naturalWidth >= availableWidthPx * 0.70f

            val ars = FloatArray(count) { i -> effectiveAspectRatio(rowImages[i]) }
            val arSum = ars.sum().coerceAtLeast(0.1f)

            val rowHeight: Int
            val widths = IntArray(count)

            if (shouldJustify) {
                rowHeight = (photoAreaWidth / arSum)
                    .roundToInt()
                    .coerceIn(minRowHeight, maxRowHeight)
                // Allocate widths proportionally across all tiles with largest-remainder rounding
                // so no individual tile is ever squeezed or stretched to absorb clamping slack.
                var allocated = 0
                val remainders = FloatArray(count)
                for (i in 0 until count) {
                    val exact = photoAreaWidth * (ars[i] / arSum)
                    val floored = exact.toInt().coerceAtLeast(1)
                    widths[i] = floored
                    remainders[i] = exact - floored
                    allocated += floored
                }
                var slack = photoAreaWidth - allocated
                if (slack > 0) {
                    val order = IntArray(count) { it }
                    // Small insertion sort (typically count <= 8) to avoid boxed List/Comparator allocations.
                    for (a in 1 until count) {
                        val keySlot = order[a]
                        val keyRem = remainders[keySlot]
                        var b = a - 1
                        while (b >= 0 && remainders[order[b]] < keyRem) {
                            order[b + 1] = order[b]
                            b--
                        }
                        order[b + 1] = keySlot
                    }
                    var k = 0
                    while (slack > 0) {
                        widths[order[k % count]] += 1
                        slack--
                        k++
                    }
                } else if (slack < 0) {
                    val order = IntArray(count) { it }
                    for (a in 1 until count) {
                        val keySlot = order[a]
                        val keyRem = remainders[keySlot]
                        var b = a - 1
                        while (b >= 0 && remainders[order[b]] > keyRem) {
                            order[b + 1] = order[b]
                            b--
                        }
                        order[b + 1] = keySlot
                    }
                    var k = 0
                    while (slack < 0 && k < count * 4) {
                        val slot = order[k % count]
                        if (widths[slot] > 1) {
                            widths[slot] -= 1
                            slack++
                        }
                        k++
                    }
                }
            } else {
                rowHeight = desiredRowHeight
                var totalW = 0
                for (i in 0 until count) {
                    widths[i] = (ars[i] * rowHeight).roundToInt().coerceAtLeast(1)
                    totalW += widths[i]
                }
                if (totalW > photoAreaWidth) {
                    val scale = photoAreaWidth.toFloat() / totalW.toFloat()
                    for (i in 0 until count) {
                        widths[i] = (widths[i] * scale).roundToInt().coerceAtLeast(1)
                    }
                }
            }

            val tiles = ArrayList<MosaicTile>(count)
            var xAcc = 0
            for (i in 0 until count) {
                tiles.add(MosaicTile(image = rowImages[i], xOffsetPx = xAcc, widthPx = widths[i]))
                xAcc += widths[i] + spacingPx
            }
            val firstId = rowImages.first().id
            entries.add(
                MosaicEntry.PhotoRow(
                    key = "mrow:$groupIdx:$rowCounter:$firstId",
                    tiles = tiles,
                    heightPx = rowHeight + extraRowHeightPx,
                )
            )
            rowCounter++
        }
    }
    return entries
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PhotoGrid(
    images: List<MediaImage>,
    padding: PaddingValues,
    gridState: LazyGridState,
    cellSize: Dp,
    onCellSizeChange: ((Dp) -> Unit)? = null,
    layoutMode: PhotoGridLayout = PhotoGridLayout.GRID,
    animateGifThumbnails: Boolean = false,
    showTimeline: Boolean = false,
    showDateBubble: Boolean = showTimeline,
    timelineDateSource: TimelineDateSource = TimelineDateSource.DATE_TAKEN,
    timelineDateFormat: TimelineDateFormat = TimelineDateFormat.SYSTEM_DEFAULT,
    customTimelineDateFormat: String = "d. MMMM yyyy",
    useRelativeDates: Boolean = true,
    showDayOfWeek: Boolean = false,
    abbreviateDayOfWeek: Boolean = false,
    smartYearHiding: Boolean = true,
    cornerStyle: CornerStyle = CornerStyle.ROUNDED,
    gridSpacing: GridSpacing = GridSpacing.STANDARD,
    showVideoDuration: Boolean = true,
    showFormatBadge: Boolean = true,
    showFileNames: Boolean = false,
    showFastScrollbar: Boolean = true,
    selectedIds: Set<Long> = emptySet(),
    favorites: Set<Long> = emptySet(),
    showFavoriteBadge: Boolean = true,
    onToggleSelection: ((Long) -> Unit)? = null,
    onSetSelection: ((Long, Boolean) -> Unit)? = null,
    onSetBatchSelection: ((Collection<Long>, Boolean) -> Unit)? = null,
    onSetDateSelection: ((List<Long>, Boolean) -> Unit)? = null,
    onInvalidMedia: ((MediaImage) -> Unit)? = null,
    onRegisterBoundsResolver: (((Long) -> Rect?) -> Unit)? = null,
    onRegisterScrollToMedia: ((suspend (Long) -> Unit) -> Unit)? = null,
    onOpen: (MediaImage) -> Unit,
) {
    val currentLocale = rememberAppLocale()
    val todayString = stringResource(R.string.timeline_today)
    val yesterdayString = stringResource(R.string.timeline_yesterday)

    val sameYearFormatter = remember(currentLocale, timelineDateFormat, showDayOfWeek, abbreviateDayOfWeek, smartYearHiding, customTimelineDateFormat) {
        getTimelineFormatter(timelineDateFormat, isSameYear = true, showDayOfWeek = showDayOfWeek, locale = currentLocale, customPattern = customTimelineDateFormat, abbreviateDayOfWeek = abbreviateDayOfWeek, smartYearHiding = smartYearHiding)
    }
    val otherYearFormatter = remember(currentLocale, timelineDateFormat, showDayOfWeek, abbreviateDayOfWeek, smartYearHiding, customTimelineDateFormat) {
        getTimelineFormatter(timelineDateFormat, isSameYear = false, showDayOfWeek = showDayOfWeek, locale = currentLocale, customPattern = customTimelineDateFormat, abbreviateDayOfWeek = abbreviateDayOfWeek, smartYearHiding = smartYearHiding)
    }

    val groups = remember(images, showTimeline, timelineDateSource, timelineDateFormat, customTimelineDateFormat, useRelativeDates, showDayOfWeek, abbreviateDayOfWeek, smartYearHiding, currentLocale, todayString, yesterdayString, sameYearFormatter, otherYearFormatter) {
        if (showTimeline) {
            val zone = ZoneId.systemDefault()
            val today = LocalDate.now()
            val dayCache = HashMap<LocalDate, String>()
            images.groupBy { image ->
                val date = Instant.ofEpochMilli(image.timelineTimestamp(timelineDateSource)).atZone(zone).toLocalDate()
                dayCache.getOrPut(date) {
                    formatTimelineDate(
                        date = date,
                        today = today,
                        sameYearFormatter = sameYearFormatter,
                        otherYearFormatter = otherYearFormatter,
                        useRelativeDates = useRelativeDates,
                        todayString = todayString,
                        yesterdayString = yesterdayString,
                        smartYearHiding = smartYearHiding,
                    )
                }
            }.entries.toList()
        } else listOf("" to images).map { object : Map.Entry<String, List<MediaImage>> {
            override val key = it.first
            override val value = it.second
        } }
    }
    val timelineItems = remember(groups, showTimeline) {
        buildList<MediaImage?> {
            groups.forEach { group ->
                if (showTimeline) add(null)
                addAll(group.value)
            }
        }
    }
    val layoutDirection = LocalLayoutDirection.current
    val startPadding = padding.calculateStartPadding(layoutDirection)
    val endPadding = padding.calculateEndPadding(layoutDirection)
    val topPadding = padding.calculateTopPadding()
    val bottomPadding = padding.calculateBottomPadding()
    val screenWidthDp = LocalConfiguration.current.screenWidthDp.toFloat()
    val density = LocalDensity.current
    val actualColumns = remember(screenWidthDp, cellSize, gridSpacing, density, startPadding, endPadding) {
        GridCalculations.calculatePhotoColumns(
            screenWidthDp = screenWidthDp,
            cellSizeDp = cellSize.value,
            gridSpacingDp = gridSpacing.dp.toFloat(),
            density = density,
            horizontalPaddingDp = (startPadding + endPadding).value / 2f
        )
    }

    val spacingPx = remember(gridSpacing, density) { with(density) { gridSpacing.dp.dp.roundToPx() } }
    val topPaddingPx = remember(gridSpacing, density) { with(density) { (gridSpacing.dp + 3).dp.roundToPx() } }
    val bottomPaddingPx = remember(gridSpacing, bottomPadding, density) { with(density) { ((gridSpacing.dp + 3).dp + bottomPadding).roundToPx() } }

    var measuredContainerWidthPx by remember { mutableIntStateOf(0) }
    val fallbackAvailableWidthPx = remember(screenWidthDp, gridSpacing, density, startPadding, endPadding) {
        with(density) { (screenWidthDp.dp - startPadding - endPadding - (gridSpacing.dp * 2).dp).roundToPx().coerceAtLeast(1) }
    }
    val availableWidthPx = if (measuredContainerWidthPx > spacingPx * 2) {
        (measuredContainerWidthPx - spacingPx * 2).coerceAtLeast(1)
    } else {
        fallbackAvailableWidthPx
    }

    val fileNameLabelHeightDp = remember(density) { with(density) { 16.sp.toDp() + 6.dp } }
    val fileNameLabelHeightPx = remember(showFileNames, density, fileNameLabelHeightDp) {
        if (showFileNames) with(density) { fileNameLabelHeightDp.roundToPx() } else 0
    }
    val estimatedPhotoHeight = remember(actualColumns, availableWidthPx, spacingPx, fileNameLabelHeightPx) {
        val cols = actualColumns.coerceAtLeast(1)
        maxOf(1, (availableWidthPx - spacingPx * (cols - 1)) / cols) + fileNameLabelHeightPx
    }
    val estimatedHeaderHeight = remember(density) { with(density) { 50.dp.roundToPx() } }

    val photoHeight = estimatedPhotoHeight
    val headerHeight = estimatedHeaderHeight

    val isMosaic = layoutMode == PhotoGridLayout.MOSAIC
    val mosaicListState: LazyListState = rememberLazyListState()
    val mosaicTargetRowHeightPx = remember(cellSize, density) {
        val raw = with(density) { cellSize.roundToPx() }.coerceAtLeast(48)
        ((raw + 2) / 4) * 4
    }

    val mosaicEntries = remember(isMosaic, groups, showTimeline, availableWidthPx, mosaicTargetRowHeightPx, spacingPx, headerHeight, fileNameLabelHeightPx) {
        if (!isMosaic) emptyList()
        else buildMosaicEntries(
            groups = groups,
            showTimeline = showTimeline,
            availableWidthPx = availableWidthPx,
            targetRowHeightPx = mosaicTargetRowHeightPx,
            spacingPx = spacingPx,
            headerHeightPx = headerHeight,
            extraRowHeightPx = fileNameLabelHeightPx,
        )
    }

    val rowLayout = remember(isMosaic, groups, showTimeline, actualColumns, timelineItems.size, mosaicEntries) {
        if (isMosaic) {
            val count = maxOf(mosaicEntries.size, 1)
            val itemToRow = IntArray(count) { it }
            val rowToItem = IntArray(count) { it }
            val isRowHeader = BooleanArray(count) { idx ->
                idx < mosaicEntries.size && mosaicEntries[idx] is MosaicEntry.Header
            }
            Triple(count, itemToRow, Pair(rowToItem, isRowHeader))
        } else {
            val cols = actualColumns.coerceAtLeast(1)
            val totalCount = timelineItems.size
            val itemToRow = IntArray(totalCount)
            val rowToItem = ArrayList<Int>()
            val isRowHeaderList = ArrayList<Boolean>()
            var itemIdx = 0
            var rowIdx = 0

            if (showTimeline) {
                for (group in groups) {
                    if (itemIdx < totalCount) {
                        itemToRow[itemIdx] = rowIdx
                        rowToItem.add(itemIdx)
                        isRowHeaderList.add(true)
                        itemIdx++
                        rowIdx++
                    }
                    val photoCount = group.value.size
                    var photoInGroup = 0
                    while (photoInGroup < photoCount && itemIdx < totalCount) {
                        rowToItem.add(itemIdx)
                        isRowHeaderList.add(false)
                        val inThisRow = minOf(cols, photoCount - photoInGroup)
                        for (c in 0 until inThisRow) {
                            if (itemIdx < totalCount) {
                                itemToRow[itemIdx] = rowIdx
                                itemIdx++
                                photoInGroup++
                            }
                        }
                        rowIdx++
                    }
                }
            } else {
                while (itemIdx < totalCount) {
                    rowToItem.add(itemIdx)
                    isRowHeaderList.add(false)
                    val inThisRow = minOf(cols, totalCount - itemIdx)
                    for (c in 0 until inThisRow) {
                        itemToRow[itemIdx] = rowIdx
                        itemIdx++
                    }
                    rowIdx++
                }
            }
            val totalRows = maxOf(rowIdx, 1)
            val isRowHeader = BooleanArray(totalRows) { if (it < isRowHeaderList.size) isRowHeaderList[it] else false }
            Triple(totalRows, itemToRow, Pair(rowToItem.toIntArray(), isRowHeader))
        }
    }
    val totalRows = rowLayout.first
    val itemToRow = rowLayout.second
    val rowToItem = rowLayout.third.first
    val isRowHeader = rowLayout.third.second

    val rowMetrics = remember(isMosaic, rowLayout, mosaicEntries, photoHeight, headerHeight, spacingPx, topPaddingPx, bottomPaddingPx) {
        val offsets = IntArray(totalRows)
        var acc = topPaddingPx
        for (r in 0 until totalRows) {
            offsets[r] = acc
            val h = if (isMosaic) {
                mosaicEntries.getOrNull(r)?.heightPx ?: photoHeight
            } else {
                if (isRowHeader[r]) headerHeight else photoHeight
            }
            acc += h + spacingPx
        }
        offsets to maxOf(acc + bottomPaddingPx, 1)
    }
    val rowOffsets = rowMetrics.first
    val totalContentHeight = rowMetrics.second

    var scrubberDragging by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableFloatStateOf(0f) }
    var scrubTargetIndex by remember(timelineItems, mosaicEntries) { mutableIntStateOf(0) }
    var scrubThumbIndex by remember(timelineItems, mosaicEntries) { mutableIntStateOf(0) }
    var suppressReleaseClickId by remember { mutableStateOf<Long?>(null) }
    val scrubberScope = rememberCoroutineScope()

    val scrollFractionState = remember(isMosaic, totalRows, rowOffsets, totalContentHeight) {
        derivedStateOf {
            if (scrubberDragging) {
                scrubFraction
            } else if (isMosaic) {
                val layoutInfo = mosaicListState.layoutInfo
                val visibleItems = layoutInfo.visibleItemsInfo
                if (totalRows <= 1 || visibleItems.isEmpty()) {
                    0f
                } else if (!mosaicListState.canScrollForward) {
                    1f
                } else if (!mosaicListState.canScrollBackward && mosaicListState.firstVisibleItemScrollOffset == 0) {
                    0f
                } else {
                    val viewportHeight = layoutInfo.viewportSize.height.toFloat()
                    val maxScrollPx = (totalContentHeight - viewportHeight).coerceAtLeast(1f)
                    val firstItem = visibleItems.first()
                    val rowStartPx = rowOffsets.getOrElse(firstItem.index) { 0 }
                    val currentScrollPx = rowStartPx - firstItem.offset
                    (currentScrollPx / maxScrollPx).coerceIn(0f, 1f)
                }
            } else {
                val layoutInfo = gridState.layoutInfo
                val visibleItems = layoutInfo.visibleItemsInfo
                if (totalRows <= 1 || visibleItems.isEmpty()) {
                    0f
                } else if (!gridState.canScrollForward) {
                    1f
                } else if (!gridState.canScrollBackward && gridState.firstVisibleItemScrollOffset == 0) {
                    0f
                } else {
                    val viewportHeight = layoutInfo.viewportSize.height.toFloat()
                    val maxScrollPx = (totalContentHeight - viewportHeight).coerceAtLeast(1f)
                    val firstItem = visibleItems.first()
                    val row = itemToRow.getOrElse(firstItem.index) { 0 }
                    val rowStartPx = rowOffsets.getOrElse(row) { 0 }
                    val currentScrollPx = rowStartPx - firstItem.offset.y
                    (currentScrollPx / maxScrollPx).coerceIn(0f, 1f)
                }
            }
        }
    }
    val visibleDateState = remember(isMosaic, timelineItems, mosaicEntries) {
        derivedStateOf {
            if (isMosaic) {
                if (mosaicEntries.isEmpty()) return@derivedStateOf null
                val visibleIndex = if (scrubberDragging) scrubThumbIndex else mosaicListState.firstVisibleItemIndex
                val index = visibleIndex.coerceIn(0, mosaicEntries.lastIndex)
                for (i in index..mosaicEntries.lastIndex) {
                    when (val entry = mosaicEntries[i]) {
                        is MosaicEntry.PhotoRow -> entry.tiles.firstOrNull()?.image?.let { return@derivedStateOf it }
                        is MosaicEntry.Header -> entry.firstMedia?.let { return@derivedStateOf it }
                    }
                }
                for (i in index downTo 0) {
                    when (val entry = mosaicEntries[i]) {
                        is MosaicEntry.PhotoRow -> entry.tiles.firstOrNull()?.image?.let { return@derivedStateOf it }
                        is MosaicEntry.Header -> entry.firstMedia?.let { return@derivedStateOf it }
                    }
                }
                null
            } else {
                if (timelineItems.isEmpty()) return@derivedStateOf null
                val visibleIndex = if (scrubberDragging) scrubThumbIndex else gridState.firstVisibleItemIndex
                val index = visibleIndex.coerceIn(0, timelineItems.lastIndex)
                var found: MediaImage? = null
                for (i in index..timelineItems.lastIndex) {
                    val item = timelineItems[i]
                    if (item != null) {
                        found = item
                        break
                    }
                }
                if (found == null) {
                    for (i in index downTo 0) {
                        val item = timelineItems[i]
                        if (item != null) {
                            found = item
                            break
                        }
                    }
                }
                found
            }
        }
    }

    val currentImages by rememberUpdatedState(images)
    val currentSelection by rememberUpdatedState(selectedIds)
    val currentSetSelection by rememberUpdatedState(onSetSelection)
    val currentSetBatchSelection by rememberUpdatedState(onSetBatchSelection)
    val currentMosaicEntries by rememberUpdatedState(mosaicEntries)
    val currentIsMosaic by rememberUpdatedState(isMosaic)
    var lastSelectedAnchorId by remember { mutableStateOf<Long?>(null) }
    var previousObservedSelection by remember { mutableStateOf(selectedIds) }
    LaunchedEffect(selectedIds) {
        if (selectedIds.isEmpty()) {
            lastSelectedAnchorId = null
        } else {
            val added = selectedIds - previousObservedSelection
            if (added.size == 1) {
                lastSelectedAnchorId = added.first()
            } else if (lastSelectedAnchorId !in selectedIds) {
                lastSelectedAnchorId = selectedIds.lastOrNull()
            }
        }
        previousObservedSelection = selectedIds
    }
    val currentCellSize by rememberUpdatedState(cellSize)
    val currentOnCellSizeChange by rememberUpdatedState(onCellSizeChange)
    val formatTimelineLabel: (Long) -> String = remember(currentLocale, timelineDateFormat, customTimelineDateFormat, showDayOfWeek, abbreviateDayOfWeek, smartYearHiding, useRelativeDates, todayString, yesterdayString, sameYearFormatter, otherYearFormatter) {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now()
        val labelFn: (Long) -> String = { timestamp ->
            val date = Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate()
            formatTimelineDate(
                date = date,
                today = today,
                sameYearFormatter = sameYearFormatter,
                otherYearFormatter = otherYearFormatter,
                useRelativeDates = useRelativeDates,
                todayString = todayString,
                yesterdayString = yesterdayString,
                smartYearHiding = smartYearHiding,
            )
        }
        labelFn
    }

    var listOriginInRoot by remember { mutableStateOf(Offset.Zero) }
    val currentSpacingPx by rememberUpdatedState(spacingPx)
    val currentFileNameLabelHeightPx by rememberUpdatedState(fileNameLabelHeightPx)

    val boundsResolver: (Long) -> Rect? = remember(gridState, mosaicListState) {
        { mediaId ->
            val labelExtra = currentFileNameLabelHeightPx
            if (currentIsMosaic) {
                val entries = currentMosaicEntries
                var matched: Rect? = null
                for (visibleRow in mosaicListState.layoutInfo.visibleItemsInfo) {
                    val entry = entries.getOrNull(visibleRow.index) as? MosaicEntry.PhotoRow ?: continue
                    val tile = entry.tiles.firstOrNull { it.image.id == mediaId } ?: continue
                    val left = listOriginInRoot.x + currentSpacingPx + tile.xOffsetPx
                    val top = listOriginInRoot.y + visibleRow.offset
                    val thumbH = (entry.heightPx - labelExtra).coerceAtLeast(1)
                    matched = Rect(left, top, left + tile.widthPx, top + thumbH)
                    break
                }
                matched
            } else {
                val visible = gridState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == mediaId }
                if (visible != null) {
                    val left = listOriginInRoot.x + visible.offset.x
                    val top = listOriginInRoot.y + visible.offset.y
                    val thumbH = (visible.size.height - labelExtra).coerceAtLeast(1)
                    Rect(left, top, left + visible.size.width, top + thumbH)
                } else {
                    null
                }
            }
        }
    }

    val currentRegisterResolver by rememberUpdatedState(onRegisterBoundsResolver)
    DisposableEffect(boundsResolver) {
        currentRegisterResolver?.invoke(boundsResolver)
        onDispose {}
    }

    val scrollToMedia: suspend (Long) -> Unit = remember(isMosaic, mosaicEntries, timelineItems, mosaicListState, gridState) {
        { mediaId ->
            if (isMosaic) {
                val targetIndex = mosaicEntries.indexOfFirst { entry ->
                    entry is MosaicEntry.PhotoRow && entry.tiles.any { tile ->
                        tile.image.id == mediaId || tile.image.pairedRaw?.id == mediaId
                    }
                }
                if (targetIndex >= 0) {
                    val visible = mosaicListState.layoutInfo.visibleItemsInfo.any { it.index == targetIndex }
                    if (!visible) {
                        mosaicListState.scrollToItem(targetIndex)
                    }
                }
            } else {
                val targetIndex = timelineItems.indexOfFirst { item ->
                    item != null && (item.id == mediaId || item.pairedRaw?.id == mediaId)
                }
                if (targetIndex >= 0) {
                    val visible = gridState.layoutInfo.visibleItemsInfo.any {
                        it.index == targetIndex || it.key == mediaId
                    }
                    if (!visible) {
                        gridState.scrollToItem(targetIndex)
                    }
                }
            }
        }
    }
    val currentRegisterScrollTo by rememberUpdatedState(onRegisterScrollToMedia)
    DisposableEffect(scrollToMedia) {
        currentRegisterScrollTo?.invoke(scrollToMedia)
        onDispose {}
    }

    Box(
        Modifier
            .fillMaxSize()
            .padding(start = startPadding, top = topPadding, end = endPadding, bottom = 0.dp)
            .onSizeChanged { measuredContainerWidthPx = it.width }
            .pointerInput(Unit) {
                if (currentOnCellSizeChange == null) return@pointerInput
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val downChanges = event.changes.filter { it.pressed }
                        if (downChanges.size >= 2) {
                            val zoom = event.calculateZoom()
                            if (kotlin.math.abs(zoom - 1f) > 0.001f) {
                                val minSize = if (currentIsMosaic) 56f else 36f
                                val maxSize = if (currentIsMosaic) 260f else 320f
                                val nextSize = (currentCellSize.value * zoom).coerceIn(minSize, maxSize)
                                currentOnCellSizeChange?.invoke(nextSize.dp)
                            }
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
    ) {
        val context = LocalContext.current
        val targetThumbnailPx = remember(actualColumns) { getThumbnailTargetSizePx(actualColumns) }
        val normalTileShape = remember(cornerStyle) { RoundedCornerShape(cornerStyle.dp.dp) }
        val selectedTileShape = remember { RoundedCornerShape(14.dp) }
        val checkBadgeShape = remember { RoundedCornerShape(50) }
        val inSelectionMode = selectedIds.isNotEmpty()

        // Prefetch 2-4 rows ahead of the viewport into ThumbnailCache so scrolling hits warm bitmaps.
        LaunchedEffect(isMosaic, mosaicEntries, timelineItems, targetThumbnailPx, actualColumns, fileNameLabelHeightPx) {
            snapshotFlow {
                if (scrubberDragging) {
                    null
                } else if (isMosaic) {
                    val visible = mosaicListState.layoutInfo.visibleItemsInfo
                    if (visible.isEmpty()) null else visible.first().index to visible.last().index
                } else {
                    val visible = gridState.layoutInfo.visibleItemsInfo
                    if (visible.isEmpty()) null else visible.first().index to visible.last().index
                }
            }
                .distinctUntilChanged()
                .collectLatest { range ->
                    val (firstIdx, lastIdx) = range ?: return@collectLatest
                    if (isMosaic) {
                        val aheadEnd = (lastIdx + 4).coerceAtMost(mosaicEntries.lastIndex)
                        val behindStart = (firstIdx - 2).coerceAtLeast(0)
                        for (r in (lastIdx + 1)..aheadEnd) {
                            val row = mosaicEntries.getOrNull(r) as? MosaicEntry.PhotoRow ?: continue
                            val imgH = (row.heightPx - fileNameLabelHeightPx).coerceAtLeast(1)
                            for (tile in row.tiles) {
                                val sz = bucketThumbnailSizePx(maxOf(tile.widthPx, imgH)).coerceAtMost(512)
                                if (!ThumbnailCache.hasExact(tile.image.id, sz)) {
                                    prefetchThumbnail(context, tile.image, sz)
                                }
                            }
                        }
                        for (r in (firstIdx - 1) downTo behindStart) {
                            val row = mosaicEntries.getOrNull(r) as? MosaicEntry.PhotoRow ?: continue
                            val imgH = (row.heightPx - fileNameLabelHeightPx).coerceAtLeast(1)
                            for (tile in row.tiles) {
                                val sz = bucketThumbnailSizePx(maxOf(tile.widthPx, imgH)).coerceAtMost(512)
                                if (!ThumbnailCache.hasExact(tile.image.id, sz)) {
                                    prefetchThumbnail(context, tile.image, sz)
                                }
                            }
                        }
                    } else {
                        val cols = actualColumns.coerceAtLeast(1)
                        val aheadCount = (cols * 3).coerceIn(8, 24)
                        val behindCount = (cols * 2).coerceIn(4, 12)
                        val aheadEnd = (lastIdx + aheadCount).coerceAtMost(timelineItems.lastIndex)
                        val behindStart = (firstIdx - behindCount).coerceAtLeast(0)
                        for (i in (lastIdx + 1)..aheadEnd) {
                            val img = timelineItems.getOrNull(i) ?: continue
                            if (!ThumbnailCache.hasExact(img.id, targetThumbnailPx)) {
                                prefetchThumbnail(context, img, targetThumbnailPx)
                            }
                        }
                        for (i in (firstIdx - 1) downTo behindStart) {
                            val img = timelineItems.getOrNull(i) ?: continue
                            if (!ThumbnailCache.hasExact(img.id, targetThumbnailPx)) {
                                prefetchThumbnail(context, img, targetThumbnailPx)
                            }
                        }
                    }
                }
        }

        if (isMosaic) {
            LazyColumn(
                state = mosaicListState,
                modifier = Modifier
                    .fillMaxSize()
                    .onGloballyPositioned { listOriginInRoot = it.positionInRoot() }
                    .pointerInput(mosaicListState, onSetSelection, onSetBatchSelection) {
                        if (currentSetSelection == null && currentSetBatchSelection == null) return@pointerInput
                        var selecting = true
                        var startId: Long? = null
                        var startPosition = Offset.Zero
                        var initialSelection = emptySet<Long>()
                        var previousDragIds = emptySet<Long>()
                        var hasDragged = false
                        var autoScrollJob: kotlinx.coroutines.Job? = null
                        val edge = 72.dp.toPx()
                        val dragSlop = 16.dp.toPx()
                        fun applyBatchSelection(ids: Collection<Long>, selected: Boolean) {
                            if (ids.isEmpty()) return
                            val batch = currentSetBatchSelection
                            if (batch != null) {
                                batch(ids, selected)
                            } else {
                                ids.forEach { currentSetSelection?.invoke(it, selected) }
                            }
                        }
                        fun mediaAtMosaic(position: Offset): Long? {
                            val entries = currentMosaicEntries
                            val rowInfo = mosaicListState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                                position.y >= item.offset && position.y <= item.offset + item.size
                            } ?: return null
                            val row = entries.getOrNull(rowInfo.index) as? MosaicEntry.PhotoRow ?: return null
                            val relX = position.x - currentSpacingPx
                            return row.tiles.firstOrNull { tile ->
                                relX >= tile.xOffsetPx && relX <= tile.xOffsetPx + tile.widthPx
                            }?.image?.id
                        }
                        detectDragGesturesAfterLongPress(
                            onDragStart = { position ->
                                val id = mediaAtMosaic(position) ?: return@detectDragGesturesAfterLongPress
                                val anchorId = lastSelectedAnchorId
                                initialSelection = currentSelection
                                startPosition = position
                                suppressReleaseClickId = id
                                hasDragged = false

                                val allImages = currentImages
                                val anchorIdx = if (
                                    anchorId != null &&
                                    initialSelection.isNotEmpty() &&
                                    anchorId in initialSelection &&
                                    id !in initialSelection &&
                                    id != anchorId
                                ) {
                                    allImages.indexOfFirst { it.id == anchorId }
                                } else -1
                                val targetIdx = if (anchorIdx >= 0) allImages.indexOfFirst { it.id == id } else -1

                                if (anchorIdx >= 0 && targetIdx >= 0) {
                                    val minIdx = minOf(anchorIdx, targetIdx)
                                    val maxIdx = maxOf(anchorIdx, targetIdx)
                                    val rangeIds = allImages.subList(minIdx, maxIdx + 1).map { it.id }
                                    selecting = true
                                    startId = anchorId
                                    previousDragIds = rangeIds.toSet()
                                    lastSelectedAnchorId = id
                                    applyBatchSelection(rangeIds, true)
                                } else {
                                    startId = id
                                    selecting = id !in initialSelection
                                    previousDragIds = setOf(id)
                                    applyBatchSelection(listOf(id), selecting)
                                }
                            },
                            onDrag = { change, _ ->
                                val sId = startId
                                if (sId != null) {
                                    val dist = (change.position - startPosition).getDistance()
                                    if (!hasDragged && dist < dragSlop) {
                                        change.consume()
                                        return@detectDragGesturesAfterLongPress
                                    }
                                    hasDragged = true
                                    val currentId = mediaAtMosaic(change.position)
                                    if (currentId != null) {
                                        val allImages = currentImages
                                        val startIndex = allImages.indexOfFirst { it.id == sId }
                                        val currIndex = allImages.indexOfFirst { it.id == currentId }
                                        if (startIndex >= 0 && currIndex >= 0) {
                                            val minIdx = minOf(startIndex, currIndex)
                                            val maxIdx = maxOf(startIndex, currIndex)
                                            val currentRangeIds = allImages.subList(minIdx, maxIdx + 1).map { it.id }.toSet()
                                            if (currentRangeIds != previousDragIds) {
                                                val entered = currentRangeIds - previousDragIds
                                                val exited = previousDragIds - currentRangeIds
                                                applyBatchSelection(entered, selecting)
                                                if (exited.isNotEmpty()) {
                                                    applyBatchSelection(exited.filter { it in initialSelection }, true)
                                                    applyBatchSelection(exited.filter { it !in initialSelection }, false)
                                                }
                                                previousDragIds = currentRangeIds
                                            }
                                        }
                                    }
                                    val scrollBy = when {
                                        change.position.y < edge -> -38f
                                        change.position.y > size.height - edge -> 38f
                                        else -> 0f
                                    }
                                    if (scrollBy != 0f && autoScrollJob?.isActive != true) {
                                        autoScrollJob = scrubberScope.launch { mosaicListState.scrollBy(scrollBy) }
                                    }
                                }
                                change.consume()
                            },
                            onDragEnd = {
                                autoScrollJob?.cancel()
                                startId = null
                                previousDragIds = emptySet()
                                scrubberScope.launch {
                                    delay(250)
                                    suppressReleaseClickId = null
                                }
                            },
                            onDragCancel = {
                                autoScrollJob?.cancel()
                                startId = null
                                previousDragIds = emptySet()
                                suppressReleaseClickId = null
                            },
                        )
                    },
                contentPadding = PaddingValues(
                    start = gridSpacing.dp.dp,
                    top = (gridSpacing.dp + 3).dp,
                    end = gridSpacing.dp.dp,
                    bottom = (gridSpacing.dp + 3).dp + bottomPadding
                ),
                verticalArrangement = Arrangement.spacedBy(gridSpacing.dp.dp),
            ) {
                items(
                    items = mosaicEntries,
                    key = { it.key },
                    contentType = {
                        when (it) {
                            is MosaicEntry.Header -> "header"
                            is MosaicEntry.PhotoRow -> "mosaic_row_${it.tiles.size}"
                        }
                    }
                ) { entry ->
                    when (entry) {
                        is MosaicEntry.Header -> {
                            val wholeDateSelected = entry.itemIds.isNotEmpty() && entry.itemIds.all { it in selectedIds }
                            val headerClickModifier = if (onSetDateSelection != null) {
                                Modifier.combinedClickable(
                                    enabled = true,
                                    indication = if (selectedIds.isNotEmpty()) LocalIndication.current else null,
                                    interactionSource = remember { MutableInteractionSource() },
                                    onClick = {
                                        if (selectedIds.isNotEmpty()) onSetDateSelection.invoke(entry.itemIds, !wholeDateSelected)
                                    },
                                    onLongClick = { onSetDateSelection.invoke(entry.itemIds, !wholeDateSelected) },
                                )
                            } else Modifier
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .then(headerClickModifier)
                                    .padding(start = 12.dp, end = 12.dp, top = 18.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    entry.title,
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                AnimatedVisibility(selectedIds.isNotEmpty()) {
                                    Text(
                                        if (wholeDateSelected) stringResource(R.string.action_deselect_date) else stringResource(R.string.action_select_date),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }

                        is MosaicEntry.PhotoRow -> {
                            val rowHeightDp = with(density) { entry.heightPx.toDp() }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(rowHeightDp),
                                horizontalArrangement = Arrangement.spacedBy(gridSpacing.dp.dp),
                            ) {
                                entry.tiles.forEach { tile ->
                                    val image = tile.image
                                    val selected = inSelectionMode && image.id in selectedIds
                                    val tileWidthDp = with(density) { tile.widthPx.toDp() }
                                    val imageHeightPx = (entry.heightPx - fileNameLabelHeightPx).coerceAtLeast(1)
                                    val tileTargetPx = remember(tile.widthPx, imageHeightPx) {
                                        bucketThumbnailSizePx(maxOf(tile.widthPx, imageHeightPx)).coerceAtMost(512)
                                    }
                                    val thumbMod = if (selected) {
                                        Modifier
                                            .fillMaxSize()
                                            .graphicsLayer {
                                                scaleX = 0.91f
                                                scaleY = 0.91f
                                            }
                                    } else {
                                        Modifier.fillMaxSize()
                                    }
                                    if (showFileNames) {
                                        Column(
                                            Modifier
                                                .width(tileWidthDp)
                                                .fillMaxHeight()
                                                .combinedClickable(
                                                    onClick = {
                                                        if (suppressReleaseClickId == image.id) suppressReleaseClickId = null
                                                        else onOpen(image)
                                                    },
                                                    onLongClick = null
                                                )
                                        ) {
                                            Box(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .weight(1f)
                                                    .clip(if (selected) selectedTileShape else normalTileShape)
                                            ) {
                                                MediaThumbnail(
                                                    image = image,
                                                    modifier = thumbMod,
                                                    targetSizePx = tileTargetPx,
                                                    showVideoDuration = showVideoDuration,
                                                    showFormatBadge = showFormatBadge,
                                                    isFavorite = showFavoriteBadge && (image.id in favorites),
                                                    animateGifs = animateGifThumbnails,
                                                    isScrubbing = scrubberDragging,
                                                    onInvalidMedia = onInvalidMedia,
                                                )
                                                if (inSelectionMode || selected) {
                                                    androidx.compose.animation.AnimatedVisibility(
                                                        visible = selected,
                                                        enter = fadeIn(tween(120)) + scaleIn(tween(160)),
                                                        exit = fadeOut(tween(100)) + scaleOut(tween(120)),
                                                        modifier = Modifier.align(Alignment.TopEnd).padding(7.dp)
                                                    ) {
                                                        Icon(
                                                            Icons.Filled.CheckCircle,
                                                            "Selected",
                                                            tint = MaterialTheme.colorScheme.primary,
                                                            modifier = Modifier
                                                                .size(27.dp)
                                                                .background(MaterialTheme.colorScheme.surface, checkBadgeShape)
                                                        )
                                                    }
                                                }
                                            }
                                            Text(
                                                text = image.name,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(fileNameLabelHeightDp)
                                                    .padding(horizontal = 2.dp, vertical = 2.dp),
                                            )
                                        }
                                    } else {
                                        Box(
                                            Modifier
                                                .width(tileWidthDp)
                                                .fillMaxHeight()
                                                .clip(if (selected) selectedTileShape else normalTileShape)
                                                .combinedClickable(
                                                    onClick = {
                                                        if (suppressReleaseClickId == image.id) suppressReleaseClickId = null
                                                        else onOpen(image)
                                                    },
                                                    onLongClick = null
                                                )
                                        ) {
                                            MediaThumbnail(
                                                image = image,
                                                modifier = thumbMod,
                                                targetSizePx = tileTargetPx,
                                                showVideoDuration = showVideoDuration,
                                                showFormatBadge = showFormatBadge,
                                                isFavorite = showFavoriteBadge && (image.id in favorites),
                                                animateGifs = animateGifThumbnails,
                                                isScrubbing = scrubberDragging,
                                                onInvalidMedia = onInvalidMedia,
                                            )
                                            if (inSelectionMode || selected) {
                                                androidx.compose.animation.AnimatedVisibility(
                                                    visible = selected,
                                                    enter = fadeIn(tween(120)) + scaleIn(tween(160)),
                                                    exit = fadeOut(tween(100)) + scaleOut(tween(120)),
                                                    modifier = Modifier.align(Alignment.TopEnd).padding(7.dp)
                                                ) {
                                                    Icon(
                                                        Icons.Filled.CheckCircle,
                                                        "Selected",
                                                        tint = MaterialTheme.colorScheme.primary,
                                                        modifier = Modifier
                                                            .size(27.dp)
                                                            .background(MaterialTheme.colorScheme.surface, checkBadgeShape)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Adaptive(cellSize),
                modifier = Modifier
                    .fillMaxSize()
                    .onGloballyPositioned { listOriginInRoot = it.positionInRoot() }
                    .pointerInput(gridState, onSetSelection, onSetBatchSelection) {
                        if (currentSetSelection == null && currentSetBatchSelection == null) return@pointerInput
                        var selecting = true
                        var startId: Long? = null
                        var startPosition = Offset.Zero
                        var initialSelection = emptySet<Long>()
                        var previousDragIds = emptySet<Long>()
                        var hasDragged = false
                        var autoScrollJob: kotlinx.coroutines.Job? = null
                        val edge = 72.dp.toPx()
                        val dragSlop = 16.dp.toPx()
                        fun applyBatchSelection(ids: Collection<Long>, selected: Boolean) {
                            if (ids.isEmpty()) return
                            val batch = currentSetBatchSelection
                            if (batch != null) {
                                batch(ids, selected)
                            } else {
                                ids.forEach { currentSetSelection?.invoke(it, selected) }
                            }
                        }
                        fun mediaAt(position: Offset) = gridState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                            item.key is Long &&
                                position.x >= item.offset.x && position.x <= item.offset.x + item.size.width &&
                                position.y >= item.offset.y && position.y <= item.offset.y + item.size.height
                        }?.key as? Long
                        detectDragGesturesAfterLongPress(
                            onDragStart = { position ->
                                val id = mediaAt(position) ?: return@detectDragGesturesAfterLongPress
                                val anchorId = lastSelectedAnchorId
                                initialSelection = currentSelection
                                startPosition = position
                                suppressReleaseClickId = id
                                hasDragged = false

                                val allImages = currentImages
                                val anchorIdx = if (
                                    anchorId != null &&
                                    initialSelection.isNotEmpty() &&
                                    anchorId in initialSelection &&
                                    id !in initialSelection &&
                                    id != anchorId
                                ) {
                                    allImages.indexOfFirst { it.id == anchorId }
                                } else -1
                                val targetIdx = if (anchorIdx >= 0) allImages.indexOfFirst { it.id == id } else -1

                                if (anchorIdx >= 0 && targetIdx >= 0) {
                                    val minIdx = minOf(anchorIdx, targetIdx)
                                    val maxIdx = maxOf(anchorIdx, targetIdx)
                                    val rangeIds = allImages.subList(minIdx, maxIdx + 1).map { it.id }
                                    selecting = true
                                    startId = anchorId
                                    previousDragIds = rangeIds.toSet()
                                    lastSelectedAnchorId = id
                                    applyBatchSelection(rangeIds, true)
                                } else {
                                    startId = id
                                    selecting = id !in initialSelection
                                    previousDragIds = setOf(id)
                                    applyBatchSelection(listOf(id), selecting)
                                }
                            },
                            onDrag = { change, _ ->
                                val sId = startId
                                if (sId != null) {
                                    val dist = (change.position - startPosition).getDistance()
                                    if (!hasDragged && dist < dragSlop) {
                                        change.consume()
                                        return@detectDragGesturesAfterLongPress
                                    }
                                    hasDragged = true
                                    val currentId = mediaAt(change.position)
                                    if (currentId != null) {
                                        val allImages = currentImages
                                        val startIndex = allImages.indexOfFirst { it.id == sId }
                                        val currIndex = allImages.indexOfFirst { it.id == currentId }
                                        if (startIndex >= 0 && currIndex >= 0) {
                                            val minIdx = minOf(startIndex, currIndex)
                                            val maxIdx = maxOf(startIndex, currIndex)
                                            val currentRangeIds = allImages.subList(minIdx, maxIdx + 1).map { it.id }.toSet()
                                            if (currentRangeIds != previousDragIds) {
                                                val entered = currentRangeIds - previousDragIds
                                                val exited = previousDragIds - currentRangeIds
                                                applyBatchSelection(entered, selecting)
                                                if (exited.isNotEmpty()) {
                                                    applyBatchSelection(exited.filter { it in initialSelection }, true)
                                                    applyBatchSelection(exited.filter { it !in initialSelection }, false)
                                                }
                                                previousDragIds = currentRangeIds
                                            }
                                        }
                                    }
                                    val scrollBy = when {
                                        change.position.y < edge -> -38f
                                        change.position.y > size.height - edge -> 38f
                                        else -> 0f
                                    }
                                    if (scrollBy != 0f && autoScrollJob?.isActive != true) {
                                        autoScrollJob = scrubberScope.launch { gridState.scrollBy(scrollBy) }
                                    }
                                }
                                change.consume()
                            },
                            onDragEnd = {
                                autoScrollJob?.cancel()
                                startId = null
                                previousDragIds = emptySet()
                                scrubberScope.launch {
                                    delay(250)
                                    suppressReleaseClickId = null
                                }
                            },
                            onDragCancel = {
                                autoScrollJob?.cancel()
                                startId = null
                                previousDragIds = emptySet()
                                suppressReleaseClickId = null
                            },
                        )
                    },
                contentPadding = PaddingValues(
                    start = gridSpacing.dp.dp,
                    top = (gridSpacing.dp + 3).dp,
                    end = gridSpacing.dp.dp,
                    bottom = (gridSpacing.dp + 3).dp + bottomPadding
                ),
                horizontalArrangement = Arrangement.spacedBy(gridSpacing.dp.dp),
                verticalArrangement = Arrangement.spacedBy(gridSpacing.dp.dp),
            ) {
                groups.forEach { group ->
                    if (showTimeline) {
                        item(key = "header:${group.key}", span = { GridItemSpan(maxLineSpan) }, contentType = "header") {
                            val ids = remember(group.value) { group.value.map { it.id } }
                            val wholeDateSelected = ids.isNotEmpty() && ids.all { it in selectedIds }
                            val headerClickModifier = if (onSetDateSelection != null) {
                                Modifier.combinedClickable(
                                    enabled = true,
                                    indication = if (selectedIds.isNotEmpty()) LocalIndication.current else null,
                                    interactionSource = remember { MutableInteractionSource() },
                                    onClick = {
                                        if (selectedIds.isNotEmpty()) onSetDateSelection.invoke(ids, !wholeDateSelected)
                                    },
                                    onLongClick = { onSetDateSelection.invoke(ids, !wholeDateSelected) },
                                )
                            } else Modifier
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .then(headerClickModifier)
                                    .padding(start = 12.dp, end = 12.dp, top = 18.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    group.key, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary
                                )
                                AnimatedVisibility(selectedIds.isNotEmpty()) {
                                    Text(
                                        if (wholeDateSelected) stringResource(R.string.action_deselect_date) else stringResource(R.string.action_select_date),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                    items(group.value, key = { it.id }, contentType = { "photo" }) { image ->
                        val selected = inSelectionMode && image.id in selectedIds
                        val tileThumbMod = if (selected) {
                            Modifier.fillMaxSize().graphicsLayer {
                                scaleX = .91f; scaleY = .91f
                            }
                        } else {
                            Modifier.fillMaxSize()
                        }
                        if (showFileNames) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .combinedClickable(
                                        onClick = {
                                            if (suppressReleaseClickId == image.id) suppressReleaseClickId = null
                                            else onOpen(image)
                                        },
                                        onLongClick = null
                                    )
                            ) {
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(1f)
                                        .clip(if (selected) selectedTileShape else normalTileShape)
                                ) {
                                    MediaThumbnail(
                                        image = image,
                                        modifier = tileThumbMod,
                                        targetSizePx = targetThumbnailPx,
                                        showVideoDuration = showVideoDuration,
                                        showFormatBadge = showFormatBadge,
                                        isFavorite = showFavoriteBadge && (image.id in favorites),
                                        animateGifs = animateGifThumbnails,
                                        isScrubbing = scrubberDragging,
                                        onInvalidMedia = onInvalidMedia,
                                    )
                                    if (inSelectionMode || selected) {
                                        androidx.compose.animation.AnimatedVisibility(
                                            selected,
                                            enter = fadeIn(tween(120)) + scaleIn(tween(160)),
                                            exit = fadeOut(tween(100)) + scaleOut(tween(120)),
                                            modifier = Modifier.align(Alignment.TopEnd).padding(7.dp)
                                        ) {
                                            Icon(
                                                Icons.Filled.CheckCircle, "Selected", tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(27.dp).background(
                                                    MaterialTheme.colorScheme.surface,
                                                    checkBadgeShape
                                                )
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = image.name,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(fileNameLabelHeightDp)
                                        .padding(horizontal = 2.dp, vertical = 2.dp),
                                )
                            }
                        } else {
                            Box(
                                Modifier
                                    .aspectRatio(1f)
                                    .clip(if (selected) selectedTileShape else normalTileShape)
                                    .combinedClickable(
                                        onClick = {
                                            if (suppressReleaseClickId == image.id) suppressReleaseClickId = null
                                            else onOpen(image)
                                        },
                                        onLongClick = null
                                    )
                            ) {
                                MediaThumbnail(
                                    image = image,
                                    modifier = tileThumbMod,
                                    targetSizePx = targetThumbnailPx,
                                    showVideoDuration = showVideoDuration,
                                    showFormatBadge = showFormatBadge,
                                    isFavorite = showFavoriteBadge && (image.id in favorites),
                                    animateGifs = animateGifThumbnails,
                                    isScrubbing = scrubberDragging,
                                    onInvalidMedia = onInvalidMedia,
                                )
                                if (inSelectionMode || selected) {
                                    AnimatedVisibility(
                                        selected,
                                        enter = fadeIn(tween(120)) + scaleIn(tween(160)),
                                        exit = fadeOut(tween(100)) + scaleOut(tween(120)),
                                        modifier = Modifier.align(Alignment.TopEnd).padding(7.dp)
                                    ) {
                                        Icon(
                                            Icons.Filled.CheckCircle, "Selected", tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(27.dp).background(
                                                MaterialTheme.colorScheme.surface,
                                                checkBadgeShape
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val itemCountForScroller = if (isMosaic) images.size else timelineItems.size
        if (showFastScrollbar && itemCountForScroller > 15) {
            PhotoGridFastScrollbar(
                isMosaic = isMosaic,
                mosaicListState = mosaicListState,
                gridState = gridState,
                itemCountForScroller = itemCountForScroller,
                totalRows = totalRows,
                totalContentHeight = totalContentHeight,
                rowOffsets = rowOffsets,
                rowToItem = rowToItem,
                bottomPadding = bottomPadding,
                showDateBubble = showDateBubble,
                timelineDateSource = timelineDateSource,
                formatTimelineLabel = formatTimelineLabel,
                scrubberDragging = scrubberDragging,
                onScrubberDraggingChange = { scrubberDragging = it },
                scrubFraction = { scrubFraction },
                onScrubFractionChange = { scrubFraction = it },
                onScrubTargetIndexChange = { scrubTargetIndex = it },
                onScrubThumbIndexChange = { scrubThumbIndex = it },
                scrollFractionState = scrollFractionState,
                visibleDateState = visibleDateState,
            )
        }
    }
}

@Composable
private fun BoxScope.PhotoGridFastScrollbar(
    isMosaic: Boolean,
    mosaicListState: LazyListState,
    gridState: LazyGridState,
    itemCountForScroller: Int,
    totalRows: Int,
    totalContentHeight: Int,
    rowOffsets: IntArray,
    rowToItem: IntArray,
    bottomPadding: Dp,
    showDateBubble: Boolean,
    timelineDateSource: TimelineDateSource,
    formatTimelineLabel: (Long) -> String,
    scrubberDragging: Boolean,
    onScrubberDraggingChange: (Boolean) -> Unit,
    scrubFraction: () -> Float,
    onScrubFractionChange: (Float) -> Unit,
    onScrubTargetIndexChange: (Int) -> Unit,
    onScrubThumbIndexChange: (Int) -> Unit,
    scrollFractionState: State<Float>,
    visibleDateState: State<MediaImage?>,
) {
    val density = LocalDensity.current
    val scrubberScope = rememberCoroutineScope()
    val isScrollerActive by remember(isMosaic, mosaicListState, gridState, scrubberDragging) {
        derivedStateOf {
            (if (isMosaic) mosaicListState.isScrollInProgress else gridState.isScrollInProgress) || scrubberDragging
        }
    }
    val scrollerAlphaState = animateFloatAsState(
        targetValue = if (isScrollerActive) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (isScrollerActive) 150 else 500,
            delayMillis = if (isScrollerActive) 0 else 1200
        ),
        label = "scrubberAlpha"
    )
    val scrollerVisible by remember {
        derivedStateOf { scrollerAlphaState.value > 0.01f }
    }

    val thumbColor = MaterialTheme.colorScheme.primary
    val trackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.16f)
    var scrollerTrackHeightPx by remember { mutableIntStateOf(0) }
    var frozenDragHitBoxTopPx by remember { mutableIntStateOf(0) }
    val currentScrollFractionState by rememberUpdatedState(scrollFractionState)
    val currentTrackHeightPx by rememberUpdatedState(scrollerTrackHeightPx)
    val currentScrubberDragging by rememberUpdatedState(scrubberDragging)

    val insetPx = remember(density) { with(density) { 16.dp.toPx() } }
    val thumbHeightPx = remember(density) { with(density) { 48.dp.toPx() } }
    val hitBoxExtraPx = remember(density) { with(density) { 14.dp.toPx() } }
    val hitBoxHeightDp = 76.dp
    val hitBoxHeightPx = remember(density) { with(density) { hitBoxHeightDp.toPx() } }

    fun computeLiveHitBoxTopPx(): Int {
        val trackH = currentTrackHeightPx
        if (trackH <= 0) return 0
        val maxTravelPx = (trackH.toFloat() - insetPx * 2f - thumbHeightPx).coerceAtLeast(1f)
        val liveThumbTopPx = insetPx + currentScrollFractionState.value.coerceIn(0f, 1f) * maxTravelPx
        return (liveThumbTopPx - hitBoxExtraPx)
            .roundToInt()
            .coerceIn(0, (trackH - hitBoxHeightPx.roundToInt()).coerceAtLeast(0))
    }

    if (scrollerVisible) {
        // Visual-only scrollbar track & thumb; reads scrollFraction & alpha strictly in draw phase.
        Canvas(
            Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .padding(bottom = bottomPadding)
                .width(24.dp)
                .onSizeChanged { scrollerTrackHeightPx = it.height }
                .graphicsLayer { alpha = scrollerAlphaState.value }
        ) {
            val inset = 16.dp.toPx()
            val thumbWidth = 5.dp.toPx()
            val thumbHeight = 48.dp.toPx()
            val maxTravel = (size.height - inset * 2 - thumbHeight).coerceAtLeast(0f)
            val thumbTop = inset + scrollFractionState.value.coerceIn(0f, 1f) * maxTravel
            val thumbLeft = size.width - thumbWidth - 4.dp.toPx()

            if (scrubberDragging) {
                val trackWidth = 3.dp.toPx()
                val trackLeft = size.width - trackWidth - 5.dp.toPx()
                drawRoundRect(
                    color = trackColor,
                    topLeft = Offset(trackLeft, inset),
                    size = Size(trackWidth, size.height - inset * 2),
                    cornerRadius = CornerRadius(trackWidth / 2f, trackWidth / 2f)
                )
            }

            drawRoundRect(
                color = thumbColor,
                topLeft = Offset(thumbLeft, thumbTop),
                size = Size(thumbWidth, thumbHeight),
                cornerRadius = CornerRadius(thumbWidth / 2f, thumbWidth / 2f)
            )
        }

        // Thumb-only interactive handle; reads scrollFraction strictly in placement & pointer phases.
        if (scrollerTrackHeightPx > 0) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .offset {
                        IntOffset(0, if (currentScrubberDragging) frozenDragHitBoxTopPx else computeLiveHitBoxTopPx())
                    }
                    .width(28.dp)
                    .height(hitBoxHeightDp)
                    .pointerInput(isMosaic, itemCountForScroller, totalRows, totalContentHeight, rowOffsets, rowToItem) {
                        val dragSlop = viewConfiguration.touchSlop * 0.5f
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val startX = down.position.x
                            val startY = down.position.y
                            val startFraction = currentScrollFractionState.value.coerceIn(0f, 1f)
                            val startBoxTop = computeLiveHitBoxTopPx()
                            val trackH = currentTrackHeightPx.toFloat().coerceAtLeast(1f)
                            val maxTravel = (trackH - insetPx * 2f - thumbHeightPx).coerceAtLeast(1f)
                            val viewportHeight = (if (isMosaic) {
                                mosaicListState.layoutInfo.viewportSize.height
                            } else {
                                gridState.layoutInfo.viewportSize.height
                            }).toFloat()
                            val maxScrollPx = (totalContentHeight - viewportHeight).coerceAtLeast(1f)

                            var engaged = false
                            var lastTargetIndex = -1
                            var lastOffset = -1
                            var scrubScrollJob: kotlinx.coroutines.Job? = null

                            fun updateFraction(frac: Float) {
                                val clampedFrac = frac.coerceIn(0f, 1f)
                                onScrubFractionChange(clampedFrac)
                                val targetScrollPx = (clampedFrac * maxScrollPx).toInt()
                                var targetRow = rowOffsets.binarySearch(targetScrollPx)
                                if (targetRow < 0) {
                                    targetRow = (-targetRow - 2).coerceIn(0, totalRows - 1)
                                }
                                val rowStart = rowOffsets[targetRow]
                                val remainder = (targetScrollPx - rowStart).coerceAtLeast(0)
                                val targetIndex = rowToItem[targetRow]
                                onScrubTargetIndexChange(targetIndex)

                                val thumbCenterY = insetPx + (thumbHeightPx / 2f) + clampedFrac * maxTravel
                                val thumbContentPx = (targetScrollPx + thumbCenterY.coerceIn(0f, trackH)).toInt()
                                var thumbRow = rowOffsets.binarySearch(thumbContentPx)
                                if (thumbRow < 0) {
                                    thumbRow = (-thumbRow - 2).coerceIn(0, totalRows - 1)
                                }
                                onScrubThumbIndexChange(rowToItem[thumbRow])
                                if (targetIndex != lastTargetIndex || abs(remainder - lastOffset) > 8) {
                                    lastTargetIndex = targetIndex
                                    lastOffset = remainder
                                    scrubScrollJob?.cancel()
                                    scrubScrollJob = scrubberScope.launch {
                                        if (isMosaic) {
                                            mosaicListState.scrollToItem(targetIndex, remainder)
                                        } else {
                                            gridState.scrollToItem(targetIndex, remainder)
                                        }
                                    }
                                }
                            }

                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                        ?: event.changes.firstOrNull()
                                        ?: break
                                    if (!change.pressed) break
                                    val dx = change.position.x - startX
                                    val dy = change.position.y - startY
                                    if (!engaged) {
                                        if (abs(dx) > dragSlop && abs(dx) > abs(dy) * 1.2f) {
                                            break
                                        }
                                        if (abs(dy) >= dragSlop && abs(dy) >= abs(dx)) {
                                            engaged = true
                                            frozenDragHitBoxTopPx = startBoxTop
                                            onScrubberDraggingChange(true)
                                            updateFraction(startFraction + dy / maxTravel)
                                            change.consume()
                                        }
                                    } else {
                                        updateFraction(startFraction + dy / maxTravel)
                                        change.consume()
                                    }
                                }
                            } finally {
                                if (engaged) {
                                    onScrubberDraggingChange(false)
                                    scrubScrollJob?.cancel()
                                    val targetScrollPx = (scrubFraction() * maxScrollPx).toInt()
                                    var targetRow = rowOffsets.binarySearch(targetScrollPx)
                                    if (targetRow < 0) {
                                        targetRow = (-targetRow - 2).coerceIn(0, totalRows - 1)
                                    }
                                    val rowStart = rowOffsets[targetRow]
                                    val remainder = (targetScrollPx - rowStart).coerceAtLeast(0)
                                    val targetIndex = rowToItem[targetRow]
                                    scrubberScope.launch {
                                        if (isMosaic) {
                                            mosaicListState.scrollToItem(targetIndex, remainder)
                                        } else {
                                            gridState.scrollToItem(targetIndex, remainder)
                                        }
                                    }
                                }
                            }
                        }
                    }
            )
        }
    }

    val bubbleVisible = scrubberDragging && showDateBubble && visibleDateState.value != null
    AnimatedVisibility(
        visible = bubbleVisible,
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(end = 42.dp, bottom = bottomPadding)
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val maxTravel = (constraints.maxHeight - insetPx * 2f - thumbHeightPx).coerceAtLeast(1f)
                val thumbCenterY = insetPx + (thumbHeightPx / 2f) + (scrollFractionState.value.coerceIn(0f, 1f) * maxTravel)
                val targetY = (thumbCenterY - placeable.height / 2f).coerceIn(
                    insetPx,
                    (constraints.maxHeight - insetPx - placeable.height).coerceAtLeast(insetPx)
                ).roundToInt()
                layout(placeable.width, placeable.height) {
                    placeable.placeRelative(0, targetY)
                }
            },
        enter = fadeIn(tween(120)) + scaleIn(tween(180), initialScale = .88f),
        exit = fadeOut(tween(120)) + scaleOut(tween(140), targetScale = .9f)
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            tonalElevation = 8.dp,
            color = MaterialTheme.colorScheme.primaryContainer
        ) {
            Text(
                text = visibleDateState.value?.let { formatTimelineLabel(it.timelineTimestamp(timelineDateSource)) } ?: "",
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}
