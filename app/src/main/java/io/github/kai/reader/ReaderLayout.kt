package io.github.kai.reader

import kotlin.math.ceil
import kotlin.math.roundToLong

private const val MAX_STRIP_HEIGHT_PX = 1536
private const val MAX_STRIP_PIXELS = 1024 * 1024
private const val MAX_JPEG_PREVIEW_SOURCE_PIXELS = 64L * 1024 * 1024
private const val MAX_OTHER_PREVIEW_SOURCE_PIXELS = 4L * 1024 * 1024

internal data class ReaderStrip(
    val page: ReaderPage,
    val pageNumber: Int,
    val sourceTop: Int,
    val sourceBottom: Int,
    val heightPx: Int,
    val keepRecentBitmap: Boolean,
    val fittedPage: FittedPage? = null,
    val itemHeightPx: Int = heightPx,
) {
    fun previewSlice(previewHeight: Int): ReaderPreviewSlice {
        val previewRowsPerSourceRow = previewHeight.toDouble() / page.height
        val top = sourceTop * previewRowsPerSourceRow
        val bottom = sourceBottom * previewRowsPerSourceRow
        // Include neighboring texels so filtering stays continuous between clipped strips.
        val firstRow = (top.toInt() - 1).coerceAtLeast(0)
        val endRow = (ceil(bottom).toInt() + 1).coerceAtMost(previewHeight)
        return ReaderPreviewSlice(firstRow, endRow - firstRow, top - firstRow, bottom - top)
    }
}

internal data class FittedPage(val widthPx: Int, val heightPx: Int)

private fun ReaderPage.fitInPortraitViewport(widthPx: Int, heightPx: Int): FittedPage {
    // 头显可能保留横向二维窗口，正文仍使用居中的 3:4 竖向阅读区。
    val maxWidth = minOf(widthPx.toLong(), (heightPx * 3L / 4).coerceAtLeast(1))
    val scaledWidth = (heightPx.toLong() * width + height / 2) / height
    val scaledHeight = (maxWidth * height + width / 2) / width
    return FittedPage(
        minOf(maxWidth, scaledWidth).coerceAtLeast(1).toInt(),
        minOf(heightPx.toLong(), scaledHeight).coerceAtLeast(1).toInt(),
    )
}

internal data class ReaderPreviewSlice(
    val firstRow: Int,
    val rowCount: Int,
    val topWithinSlice: Double,
    val visibleRows: Double,
)

internal data class ReaderLocation(
    val stripIndex: Int,
    val offsetPx: Int,
    val pageNumber: Int,
    val anchor: ReadingAnchor,
    val progress: Double,
)

internal fun ReadingAnchor.forReaderOpening(fitFullPage: Boolean): ReadingAnchor {
    // 仅首次打开时将旧版头显的半页进度对齐页首。1.0 是显式章尾，需按所属章节定位。
    val alignToPageStart = fitFullPage && fraction != 1.0
    return if (alignToPageStart) copy(fraction = 0.0) else this
}

internal fun ReadingAnchor.canKeepPageOffset(
    fitFullPage: Boolean,
    previousSizes: Map<String, ReaderPage>,
    appliedSizes: Map<String, ReaderPage>,
): Boolean {
    // 整页模式下每页只有一个条带，邻页补齐尺寸不会改变当前页的 key 和页内偏移。
    // 当前页自身补齐尺寸时仍需按比例重新定位，避免沿用占位图的像素偏移。
    return if (fitFullPage) previousSizes[pageId] == appliedSizes[pageId] else previousSizes == appliedSizes
}

internal data class PagePreviewRegion(val top: Double, val bottom: Double) {
    fun rows(height: Int): IntRange {
        val start = (top * height).toInt().coerceIn(0, height - 1)
        val end = ceil(bottom * height).toInt().coerceIn(start + 1, height)
        return start until end
    }
}

internal val ReaderPage.prefersTopThumbnail: Boolean
    get() = width > 0 && height.toLong() * 2 > width.toLong() * 5

internal data class ReaderProgressPreview(val page: ReaderPage, val pageNumber: Int, val region: PagePreviewRegion?)

internal class ReaderLayout(
    pages: List<ReaderPage>,
    val widthPx: Int,
    val viewportHeightPx: Int,
    private val fitFullPage: Boolean = false,
) {
    init {
        require(pages.isNotEmpty())
        require(widthPx > 0 && viewportHeightPx > 0)
    }

    private val stripHeightPx = minOf(
        viewportHeightPx,
        MAX_STRIP_HEIGHT_PX,
        (MAX_STRIP_PIXELS / widthPx).coerceAtLeast(1),
    )
    private val spans: List<PageSpan> = buildList {
        var startPx = 0L
        var firstStrip = 0
        pages.forEachIndexed { index, page ->
            val span = PageSpan(page, index + 1, widthPx, stripHeightPx, viewportHeightPx, startPx, firstStrip, fitFullPage)
            add(span)
            startPx = Math.addExact(startPx, span.heightPx)
            firstStrip = Math.addExact(firstStrip, span.stripCount)
        }
    }
    private val spansById = spans.associateBy { it.page.id }
    val pageCount: Int get() = spans.size
    val stripCount = spans.last().let { it.firstStrip + it.stripCount }
    // 仅在章尾保留最后一页对齐页首所需的空间，相邻漫画之间按实际图高衔接。
    val scrollablePx = spans.last().let {
        if (fitFullPage) it.startPx else (it.startPx + it.heightPx - viewportHeightPx).coerceAtLeast(0)
    }

    fun stripKey(index: Int): String {
        val span = pageAtStrip(index)
        return "${span.page.id}:${span.sourceEdge(index - span.firstStrip)}"
    }

    fun strip(index: Int): ReaderStrip {
        val span = pageAtStrip(index)
        val stripInPage = index - span.firstStrip
        val top = span.sourceEdge(stripInPage)
        val bottom = span.sourceEdge(stripInPage + 1)
        val height = (span.displayEdge(stripInPage + 1) - span.displayEdge(stripInPage)).toInt()
        return ReaderStrip(
            page = span.page,
            pageNumber = span.pageNumber,
            sourceTop = top,
            sourceBottom = bottom,
            heightPx = height,
            keepRecentBitmap = span.isLongPage && !span.supportsPreview,
            fittedPage = span.fittedPage,
            itemHeightPx = if (fitFullPage && index == stripCount - 1) viewportHeightPx else height,
        )
    }

    fun previewPages(firstStrip: Int, lastStrip: Int): List<ReaderPage> {
        val firstPage = pageAtStrip(firstStrip).pageNumber - 1
        val lastPage = pageAtStrip(lastStrip).pageNumber - 1
        return buildList {
            for (index in firstPage..lastPage) {
                val span = spans[index]
                if (span.supportsPreview) add(span.page)
            }
            spans.getOrNull(firstPage - 1)?.takeIf { it.supportsPreview }?.let { add(it.page) }
            spans.getOrNull(lastPage + 1)?.takeIf { it.supportsPreview }?.let { add(it.page) }
        }
    }

    fun atStrip(index: Int, offsetPx: Int): ReaderLocation {
        val span = pageAtStrip(index)
        val stripTop = span.displayEdge(index - span.firstStrip)
        return atPixels(span.startPx + stripTop + offsetPx)
    }

    fun atProgress(progress: Double): ReaderLocation {
        val fraction = progress.unitFraction()
        if (fitFullPage) {
            val pageIndex = (fraction * spans.lastIndex).roundToLong().toInt()
            return atPixels(spans[pageIndex].startPx)
        }
        return atPixels((fraction * scrollablePx).roundToLong())
    }

    fun stepReading(from: ReaderLocation, direction: Int, turnPage: Boolean): ReaderLocation {
        require(direction == -1 || direction == 1)
        val page = spans[from.pageNumber - 1]
        val top = page.startPx + page.displayEdge(from.stripIndex - page.firstStrip) + from.offsetPx
        if (!turnPage) return atPixels(top + direction * (viewportHeightPx / 6).coerceAtLeast(1))

        // 普通页对齐页首，长图最多翻一屏，避免跳过尚未显示的画格。
        val target = if (direction > 0) {
            minOf(page.startPx + page.heightPx, top + viewportHeightPx)
        } else {
            val previousStart = if (top > page.startPx) page.startPx else spans.getOrNull(from.pageNumber - 2)?.startPx ?: 0L
            maxOf(previousStart, top - viewportHeightPx)
        }
        return atPixels(target)
    }

    fun progressPreview(location: ReaderLocation): ReaderProgressPreview {
        val atChapterEnd = location.progress == 1.0
        val index = if (atChapterEnd) spans.lastIndex else location.pageNumber - 1
        val span = spans[index]
        // At the end the last page can share the viewport with an earlier top anchor.
        val useSharedThumbnail = pageCount > 1 && !span.isLongPage && !span.page.prefersTopThumbnail
        val region = if (span.heightPx <= viewportHeightPx) {
            PagePreviewRegion(0.0, 1.0).takeIf { span.page.prefersTopThumbnail }
        } else if (useSharedThumbnail) {
            null
        } else {
            val top = if (atChapterEnd) scrollablePx - span.startPx else {
                (location.anchor.fraction * span.heightPx).roundToLong()
            }
            val bottom = (top + viewportHeightPx).coerceAtMost(span.heightPx)
            val step = (viewportHeightPx / 4L).coerceAtLeast(1L)
            // Reuse a crop during small slider moves while keeping every displayed row inside the target viewport.
            val cropTop = if (atChapterEnd) top else ((top + step - 1) / step * step).coerceAtMost(bottom - 1)
            val cropBottom = if (atChapterEnd) bottom else (bottom / step * step).coerceAtLeast(cropTop + 1)
            PagePreviewRegion(cropTop.toDouble() / span.heightPx, cropBottom.toDouble() / span.heightPx)
        }
        return ReaderProgressPreview(span.page, span.pageNumber, region)
    }

    fun restoreViewport(previous: ReaderLocation?, initial: ReadingAnchor?): ReaderLocation {
        // 工具栏收放或补齐页面尺寸会改变可滚动范围，原先停在章尾时仍须显示最后一行。
        if (previous?.progress == 1.0) return atProgress(1.0)
        return atAnchor(previous?.anchor ?: initial?.forReaderOpening(fitFullPage))
    }

    fun atAnchor(anchor: ReadingAnchor?): ReaderLocation {
        if (anchor == null) return atPixels(0)
        val span = spansById[anchor.pageId] ?: return atPixels(0)
        val offset = (anchor.fraction.unitFraction() * span.heightPx).roundToLong()
        return atPixels(span.startPx + offset.coerceAtMost(span.heightPx - 1))
    }

    private fun atPixels(pixels: Long): ReaderLocation {
        val position = pixels.coerceIn(0L, scrollablePx)
        val result = spans.binarySearchBy(position) { it.startPx }
        val span = spans[if (result >= 0) result else -result - 2]
        val yInPage = position - span.startPx
        val stripInPage = span.stripAt(yInPage)
        val fraction = yInPage.toDouble() / span.heightPx
        val progress = when {
            scrollablePx == 0L -> 0.0
            fitFullPage -> (span.pageNumber - 1 + fraction) / spans.lastIndex
            else -> position.toDouble() / scrollablePx
        }
        return ReaderLocation(
            stripIndex = span.firstStrip + stripInPage,
            offsetPx = (yInPage - span.displayEdge(stripInPage)).toInt(),
            pageNumber = span.pageNumber,
            anchor = ReadingAnchor(span.page.id, fraction),
            progress = progress,
        )
    }

    private fun pageAtStrip(index: Int): PageSpan {
        val result = spans.binarySearchBy(index) { it.firstStrip }
        return spans[if (result >= 0) result else -result - 2]
    }
}

private class PageSpan(
    val page: ReaderPage,
    val pageNumber: Int,
    private val widthPx: Int,
    stripHeightPx: Int,
    viewportHeightPx: Int,
    val startPx: Long,
    val firstStrip: Int,
    fitFullPage: Boolean,
) {
    init {
        require(page.width > 0 && page.height > 0)
    }

    val fittedPage = if (fitFullPage) page.fitInPortraitViewport(widthPx, viewportHeightPx) else null
    val heightPx = fittedPage?.heightPx?.toLong() ?: projectedHeight(page.height).coerceAtLeast(1)
    val isLongPage = heightPx > 2L * viewportHeightPx
    private val previewLimit = if (page.isBaselineJpeg) MAX_JPEG_PREVIEW_SOURCE_PIXELS else MAX_OTHER_PREVIEW_SOURCE_PIXELS
    val supportsPreview = isLongPage && page.width.toLong() * page.height <= previewLimit
    private val rowsPerStrip = if (fitFullPage) page.height.toLong() else stripRows(stripHeightPx)
    val stripCount: Int = run {
        val rawCount = ((page.height - 1) / rowsPerStrip + 1).toInt()
        val lastTop = (rawCount - 1) * rowsPerStrip
        // Merge a tail that would round to zero display pixels, keeping all its source rows.
        if (rawCount > 1 && projectedHeight(lastTop.toInt()) == heightPx) rawCount - 1 else rawCount
    }

    fun sourceEdge(edge: Int): Int = if (edge == stripCount) page.height else (edge * rowsPerStrip).toInt()

    fun displayEdge(edge: Int): Long = if (edge == stripCount) heightPx else projectedHeight(sourceEdge(edge))

    fun stripAt(yInPage: Long): Int {
        var first = 0
        var last = stripCount - 1
        while (first < last) {
            val middle = first + (last - first + 1) / 2
            if (displayEdge(middle) <= yInPage) first = middle else last = middle - 1
        }
        return first
    }

    private fun projectedHeight(rows: Int): Long =
        (rows.toLong() * widthPx + page.width / 2) / page.width

    private fun stripRows(stripHeightPx: Int): Long {
        if (heightPx <= stripHeightPx) return page.height.toLong()
        val rowsForOnePixel = (page.width.toLong() + widthPx - 1) / widthPx
        val rowsAtTargetHeight = (stripHeightPx.toLong() * page.width / widthPx).coerceAtLeast(1)
        val largestRegion = (rowsAtTargetHeight + rowsForOnePixel).coerceAtMost(page.height.toLong()).toInt()
        // WebP region decoding rounds odd starting rows down, even without subsampling.
        val sample = boundedImageSampleSize(page.width, largestRegion, widthPx)
        val alignment = maxOf(2, sample)
        val alignedRows = rowsAtTargetHeight / alignment * alignment
        val minimumAlignedRows = (rowsForOnePixel + alignment - 1) / alignment * alignment
        return maxOf(alignedRows, minimumAlignedRows)
    }
}

private fun Double.unitFraction(): Double = if (isFinite()) coerceIn(0.0, 1.0) else 0.0
