package io.github.kai.reader

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest

private fun BookSummary.pageCaption(): String = if (unindexedChapterCount == 0) {
    "$chapterCount 章 · $pageCount 页"
} else "$chapterCount 章 · $unindexedChapterCount 章页数待统计"

@Composable
internal fun ReadingCaption(book: BookSummary) {
    val chapter = book.lastChapterName ?: return
    val page = book.lastPageNumber?.let { " · 第 $it 页" }.orEmpty()
    val offset = book.lastPageFraction?.takeIf { it > 0.0 }?.let { " · 页内 ${(it * 100).roundToInt()}%" }.orEmpty()
    MutedText(chapter + page + offset)
}

@Composable
private fun MutedText(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun BookScreen(
    book: BookSummary,
    covers: ImageLoader,
    reader: ReaderViewModel,
    onBack: () -> Unit,
    onOrganize: () -> Unit,
    onDelete: () -> Unit,
) {
    var requestedChapterId by rememberSaveable { mutableStateOf(book.lastChapterId) }
    var showChapters by rememberSaveable { mutableStateOf(false) }
    var showOffline by rememberSaveable { mutableStateOf(false) }
    var offlineSelection by rememberSaveable(stateSaver = listSaver<List<String>, String>(
        save = { it },
        restore = { it.toList() },
    )) { mutableStateOf<List<String>>(emptyList()) }
    val requestedOffline = reader.offlineRequest
    LaunchedEffect(requestedOffline) {
        if (requestedOffline != null && book.isWebDav) {
            offlineSelection = listOf(requestedOffline)
            showOffline = true
            reader.consumeOfflineRequest()
        }
    }
    if (showOffline && book.isWebDav) {
        val close = {
            showOffline = false
            offlineSelection = emptyList()
        }
        BackHandler(onBack = close)
        OfflineChaptersScreen(book, covers, reader, offlineSelection, { offlineSelection = it }, close)
        return
    }
    var retry by remember { mutableIntStateOf(0) }
    val result by key(requestedChapterId) {
        produceState<Result<ChapterPreview?>?>(null, book, retry) {
            value = readPreview { reader.previewChapter(book, requestedChapterId) }
        }
    }
    val preview = result?.getOrNull()
    val chapter = preview?.chapter
    val chapterStates = rememberSaveableStateHolder()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        chapterStates.SaveableStateProvider(chapter?.id.orEmpty()) {
            BookPreviewGrid(book, preview, reader, covers) { failed, retryWindow ->
                BookOverview(book, covers, reader, onBack, onOrganize, onDelete, onOffline = { showOffline = true })
                when {
                    result == null -> Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                    chapter == null -> TextButton(onClick = { retry++ }) { Text("重试加载章节") }
                    else -> {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(chapter.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                MutedText(if (chapter.isIndexed) "${chapter.pageCount} 页" else "页数待统计")
                            }
                            if (book.chapterCount > 1 || chapter.isRemote) {
                                TextButton(onClick = { showChapters = true }) { Text("章节") }
                            }
                        }
                        if (book.isWebDav && preview.needsArchiveDownload) {
                            MutedText("保存离线后可预览本章")
                        } else if (!chapter.isIndexed || preview.needsArchiveDownload) {
                            Button(onClick = { reader.loadChapterPreview(book.id, chapter.id) }) {
                                Text(if (!chapter.isIndexed) "加载本章预览" else "下载后预览")
                            }
                        } else if (failed) {
                            TextButton(onClick = retryWindow) { Text("重试加载页图") }
                        }
                    }
                }
            }
        }
    }
    if (showChapters) {
        ChapterSheet(
            book, chapter?.id, chapter?.position ?: 0, reader,
            onDismiss = { showChapters = false },
            onSelect = { requestedChapterId = it.id; showChapters = false },
            onRead = { showChapters = false; reader.openChapter(it.id) },
            onOffline = if (book.isWebDav) null else { chapter ->
                showChapters = false
                if (chapter.isOffline) reader.removeOffline(chapter.id) else reader.saveOffline(chapter.id)
            },
        )
    }
}

@Composable
private fun BookOverview(
    book: BookSummary,
    covers: ImageLoader,
    reader: ReaderViewModel,
    onBack: () -> Unit,
    onOrganize: () -> Unit,
    onDelete: () -> Unit,
    onOffline: () -> Unit,
) {
    var showActions by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) {
            Icon(painterResource(R.drawable.ic_library_back), "返回")
        }
        Text("图书详情", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        if (book.isRemote) {
            IconButton(onClick = { reader.refreshBook(book.id) }) {
                Icon(painterResource(R.drawable.ic_library_refresh), "刷新")
            }
        }
        Box {
            IconButton(onClick = { showActions = true }) {
                Icon(painterResource(R.drawable.ic_library_more), "图书操作")
            }
            DropdownMenu(expanded = showActions, onDismissRequest = { showActions = false }) {
                DropdownMenuItem(text = { Text("删除", color = MaterialTheme.colorScheme.error) }, onClick = {
                    showActions = false
                    onDelete()
                })
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        BookCover(book, covers, Modifier.width(112.dp).aspectRatio(0.72f))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(book.name, style = MaterialTheme.typography.headlineSmall)
            if (book.isWebDav) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_dav_cloud), null, Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary)
                    MutedText("WebDAV")
                }
            }
            Text(book.pageCaption())
            ReadingCaption(book)
        }
    }
    if (book.isWebDav) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { reader.resumeBook(book.id) }, modifier = Modifier.weight(1f)) {
                Icon(painterResource(R.drawable.ic_dav_cloud), null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("在线阅读")
            }
            OutlinedButton(onClick = onOffline, modifier = Modifier.weight(1f)) {
                Icon(painterResource(R.drawable.ic_dav_download), null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("保存离线")
            }
        }
        MutedText("在线按页加载，不保存漫画页")
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!book.isWebDav) {
            Button(onClick = { reader.resumeBook(book.id) }) { Text(if (book.lastReadAt == null) "开始阅读" else "继续阅读") }
        }
        if (book.lastReadAt != null) TextButton(onClick = { reader.startBook(book.id) }) { Text("从头阅读") }
        OutlinedButton(onClick = { reader.setFavorite(book) }, enabled = !reader.editingLibrary) {
            Text(if (book.isFavorite) "取消收藏" else "收藏")
        }
        OutlinedButton(onClick = onOrganize, enabled = !reader.editingLibrary) { Text("加入书架") }
    }
}

private const val FIRST_PAGE_ROW = 1
private const val FAST_ROW_INTERVAL_MS = 160L

@Composable
private fun BookPreviewGrid(
    book: BookSummary,
    preview: ChapterPreview?,
    reader: ReaderViewModel,
    covers: ImageLoader,
    header: @Composable (failed: Boolean, retry: () -> Unit) -> Unit,
) {
    val chapter = preview?.chapter
    val pageCount = if (preview == null || preview.needsArchiveDownload) 0 else preview.chapter.pageCount
    val listState = rememberLazyListState()
    var deferGridLoads by remember(listState) { mutableStateOf(false) }
    LaunchedEffect(listState) {
        var previousRowAt: Long? = null
        // One timer for the grid keeps rows crossed during a fast fling from competing with frame rendering.
        snapshotFlow { if (listState.isScrollInProgress) listState.firstVisibleItemIndex else null }
            .collectLatest { row ->
                val now = SystemClock.uptimeMillis()
                val fast = row != null && previousRowAt?.let { now - it < FAST_ROW_INTERVAL_MS } == true
                previousRowAt = if (row == null) null else now
                deferGridLoads = fast
                if (fast) {
                    delay(FAST_ROW_INTERVAL_MS)
                    deferGridLoads = false
                }
            }
    }
    var firstPageKey by rememberSaveable { mutableStateOf<String?>(null) }
    var firstPagePosition by rememberSaveable { mutableStateOf<Int?>(null) }
    var anchorColumns by rememberSaveable { mutableIntStateOf(0) }
    BoxWithConstraints(Modifier.widthIn(max = 900.dp).fillMaxSize()) {
        val columns = ((maxWidth - 22.dp) / 142.dp).toInt().coerceAtLeast(3)
        val rowCount = if (pageCount == 0) 0 else (pageCount - 1) / columns + 1
        val textMeasurer = rememberTextMeasurer()
        val labelStyle = MaterialTheme.typography.bodyMedium
        val digits = remember(textMeasurer, labelStyle) {
            List(10) { textMeasurer.measure(it.toString(), labelStyle, maxLines = 1) }
        }
        val labelSpace = with(LocalDensity.current) { digits.first().size.height.toDp() } + 5.dp
        val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
        val currentColor = MaterialTheme.colorScheme.primary
        val pages = key(book.indexedAt, chapter?.sourceVersion) {
            rememberPreviewItems(
                pageCount, blockSize = columns * 4, position = LibraryPage::position,
                visibleRange = {
                    if (deferGridLoads) return@rememberPreviewItems null
                    val firstRow = listState.firstVisibleItemIndex
                    val lastRow = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: firstRow
                    val firstPage = (firstRow - FIRST_PAGE_ROW).coerceAtLeast(0) * columns
                    firstPage..maxOf(firstPage, lastRow * columns - 1)
                },
                load = { start, end ->
                    reader.previewPages(book.id, checkNotNull(chapter).id, start, end)
                },
            )
        }
        LaunchedEffect(chapter?.id, chapter?.sourceVersion, book.indexedAt, columns, pageCount) {
            if (chapter == null || pageCount == 0) return@LaunchedEffect
            val anchor = firstPageKey
            val position = anchor?.let { readPreview { reader.previewPagePosition(book.id, chapter.id, it) }.getOrNull() }
                ?: firstPagePosition
            val columnsChanged = anchorColumns != 0 && anchorColumns != columns
            val row = position?.let { it.coerceIn(0, pageCount - 1) / columns + FIRST_PAGE_ROW }
            if (columnsChanged || (row != null && row != listState.firstVisibleItemIndex)) {
                // A previous pixel offset can skip the anchor entirely when rotation makes the rows shorter.
                listState.scrollToItem(row ?: 0, if (columnsChanged) 0 else listState.firstVisibleItemScrollOffset)
            }
            anchorColumns = columns
            snapshotFlow {
                val firstRow = listState.firstVisibleItemIndex
                val firstPage = if (firstRow < FIRST_PAGE_ROW) null else (firstRow - FIRST_PAGE_ROW) * columns
                firstPage to firstPage?.let { pages.entries[it]?.sourceKey }
            }.collect { (firstPage, sourceKey) ->
                // A fling can cross a window before its metadata arrives; keep a page anchor across column changes.
                firstPagePosition = firstPage
                firstPageKey = sourceKey
            }
        }
        LazyColumn(
            state = listState, modifier = Modifier.fillMaxSize().semantics {
                collectionInfo = CollectionInfo(rowCount + FIRST_PAGE_ROW, columns)
            },
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "book", contentType = "overview") {
                Column(Modifier.fillMaxWidth().semantics {
                    collectionItemInfo = CollectionItemInfo(0, 1, 0, columns)
                }, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    header(pages.failed) { pages.retry++ }
                }
            }
            items(rowCount, key = { it * columns }) { row ->
                val start = row * columns
                val size = minOf(columns, pageCount - start)
                // The list precomposes a whole row together; unrelated metadata windows leave its tiles intact.
                val rowPages = remember(pages, start, size) {
                    derivedStateOf(structuralEqualityPolicy()) { List(size) { pages.entries[start + it] } }
                }.value
                val numbers = remember(start, size) { List(size) { (start + it + 1).toString() } }
                val labels = Modifier.drawPageNumbers(
                    numbers, digits, columns, chapter?.lastPageNumber?.minus(start + 1), labelColor, currentColor,
                )
                Row(Modifier.fillMaxWidth().then(labels), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (column in 0 until columns) {
                        if (column >= size) {
                            Spacer(Modifier.weight(1f))
                        } else {
                            val page = rowPages[column]
                            val number = start + column + 1
                            PageTile(
                                page, number, chapter?.lastPageNumber == number, book.indexedAt, covers,
                                modifier = Modifier.weight(1f).semantics {
                                    collectionItemInfo = CollectionItemInfo(row + FIRST_PAGE_ROW, 1, column, 1)
                                }, labelSpace = labelSpace, deferGridLoads = { deferGridLoads },
                                onRead = { if (page != null) reader.openPage(book.id, page.chapterId, page.sourceKey) },
                            )
                        }
                    }
                }
            }
        }
    }
}

// All page labels use the same ten digits. Shaping them once keeps text layout out of scrolling rows.
private fun Modifier.drawPageNumbers(
    numbers: List<String>, digits: List<TextLayoutResult>, columns: Int, currentColumn: Int?,
    labelColor: Color, currentColor: Color,
) = drawBehind {
    val gap = 10.dp.roundToPx()
    val step = (size.width + gap) / columns
    val top = size.height - digits.first().size.height
    numbers.forEachIndexed { column, number ->
        var width = 0f
        for (char in number) {
            val digit = digits[char - '0']
            width += digit.getLineRight(0) - digit.getLineLeft(0)
        }
        val center = step * (column + 0.5f) - gap / 2f
        val physicalCenter = if (layoutDirection == LayoutDirection.Ltr) center else size.width - center
        var left = (physicalCenter - width / 2f).roundToInt().toFloat()
        val color = if (column == currentColumn) currentColor else labelColor
        for (char in number) {
            val digit = digits[char - '0']
            drawText(digit, color, Offset(left - digit.getLineLeft(0), top))
            left += digit.getLineRight(0) - digit.getLineLeft(0)
        }
    }
}

@Composable
private fun PageTile(
    page: LibraryPage?,
    number: Int,
    current: Boolean,
    indexedAt: Long,
    covers: ImageLoader,
    modifier: Modifier,
    labelSpace: Dp,
    deferGridLoads: () -> Boolean,
    onRead: () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    val border = if (current) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape) else Modifier
    val frame = modifier.clickable(enabled = page != null, onClick = onRead).semantics {
        contentDescription = "从第 $number 页阅读"
        if (current) stateDescription = "上次读到"
    }.padding(bottom = labelSpace).aspectRatio(0.6f).then(border)
    if (page == null) {
        Box(frame.background(MaterialTheme.colorScheme.surfaceVariant, shape))
    } else {
        PageThumbnail(remember(page.image) { page.image.readerPage() }, page.chapterId, indexedAt, covers, frame, deferGridLoads)
    }
}

@Composable
private fun ChapterRow(
    chapter: ChapterSummary,
    current: Boolean,
    onRead: (() -> Unit)?,
    onOffline: (() -> Unit)?,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(chapter.name, style = MaterialTheme.typography.titleMedium,
                color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            if (chapter.isOffline) MutedText("可离线阅读")
            chapter.lastPageNumber?.let { page ->
                val fraction = chapter.lastPageFraction
                val position = if (chapter.pageCount == 1 && fraction != null) {
                    "页内 ${(fraction * 100).roundToInt()}%"
                } else "第 $page 页"
                MutedText("已读到$position")
            }
        }
        if (current) Text("当前章", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
        Text(if (chapter.isIndexed) "${chapter.pageCount} 页" else "待统计", style = MaterialTheme.typography.bodyMedium)
        if (onRead != null) TextButton(onClick = onRead) { Text("阅读") }
        if (onOffline != null) TextButton(onClick = onOffline) {
            Text(if (chapter.isOffline) "删除离线" else "保存离线")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChapterSheet(
    book: BookSummary,
    activeId: String?,
    activeIndex: Int,
    reader: ReaderViewModel,
    onDismiss: () -> Unit,
    onSelect: (ChapterSummary) -> Unit,
    onRead: ((ChapterSummary) -> Unit)? = null,
    onOffline: ((ChapterSummary) -> Unit)? = null,
    offlineOnly: Boolean = false,
) {
    val state = rememberLazyListState(initialFirstVisibleItemIndex = activeIndex.coerceIn(0, maxOf(0, book.chapterCount - 1)))
    val chapters = key(book) {
        rememberPreviewItems(
            book.chapterCount, blockSize = 8, position = ChapterSummary::position,
            visibleRange = {
                val first = state.firstVisibleItemIndex
                val last = state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: first
                first..maxOf(first, last)
            },
            load = { start, end -> reader.previewChapters(book, start, end) },
        )
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Text(if (onRead == null) "章节目录" else "选择预览章节", Modifier.padding(horizontal = 20.dp),
            style = MaterialTheme.typography.titleLarge)
        if (chapters.failed) TextButton(onClick = { chapters.retry++ }) { Text("重试加载章节") }
        LazyColumn(
            state = state,
            modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        ) {
            items(book.chapterCount) { index ->
                val chapter = chapters.entries[index]
                if (chapter == null) {
                    Box(Modifier.fillMaxWidth().height(64.dp))
                } else {
                    ChapterRow(
                        chapter, chapter.id == activeId,
                        onRead?.let { { it(chapter) } },
                        onOffline?.takeIf { chapter.isRemote }?.let { { it(chapter) } },
                        onClick = { if (!offlineOnly || chapter.isOffline) onSelect(chapter) },
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}

internal fun previewWindow(visible: IntRange, count: Int, blockSize: Int): IntRange {
    if (count <= 0) return IntRange.EMPTY
    val first = visible.first.coerceIn(0, count - 1)
    val last = visible.last.coerceIn(first, count - 1)
    // Align the buffered query to blocks so scrolling within a block reuses the same rows.
    val start = (first / blockSize - 1).coerceAtLeast(0) * blockSize
    val end = ((last / blockSize + 2) * blockSize).coerceAtMost(count)
    return start until end
}

private class PreviewItems<T> {
    var entries by mutableStateOf<Map<Int, T>>(emptyMap())
    var failed by mutableStateOf(false)
    var retry by mutableIntStateOf(0)
}

@Composable
private fun <T> rememberPreviewItems(
    count: Int,
    blockSize: Int,
    position: (T) -> Int,
    visibleRange: () -> IntRange?,
    load: suspend (Int, Int) -> List<T>,
): PreviewItems<T> {
    val items = remember { PreviewItems<T>() }
    val visible by rememberUpdatedState(visibleRange)
    val read by rememberUpdatedState(load)
    LaunchedEffect(items, count, blockSize, items.retry) {
        if (count == 0) {
            items.entries = emptyMap()
            return@LaunchedEffect
        }
        var loadedRange: IntRange? = null
        snapshotFlow { visible()?.let { previewWindow(it, count, blockSize) } }.collectLatest { range ->
            // During a fast fling, keep the published window but cancel a query for rows already passed.
            if (range == null) return@collectLatest
            if (range == loadedRange) {
                items.failed = false
                return@collectLatest
            }
            val loaded = readPreview { read(range.first, range.last + 1) }
            ensureActive()
            items.failed = loaded.isFailure
            loaded.getOrNull()?.let {
                items.entries = it.associateBy(position)
                loadedRange = range
            }
        }
    }
    return items
}

private suspend fun <T> readPreview(load: suspend () -> T): Result<T> = try {
    Result.success(load())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}
