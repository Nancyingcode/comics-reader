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
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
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
import kotlinx.coroutines.flow.first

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
    var requestedChapterId by rememberSaveable { mutableStateOf<String?>(null) }
    var chapterMenuId by rememberSaveable { mutableStateOf<String?>(null) }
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
    val result by key(book.indexedAt) {
        produceState<Result<List<ChapterSummary>>?>(null, book, retry) {
            value = readPreview { reader.previewChapterSummaries(book) }
        }
    }
    val chapters = result?.getOrNull().orEmpty()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        BookPreviewGrid(
            book, chapters, reader, covers, requestedChapterId,
            onJumpHandled = { requestedChapterId = null },
            onChapterList = { chapterMenuId = it },
        ) {
            BookOverview(book, covers, reader, onBack, onOrganize, onDelete, onOffline = { showOffline = true })
            when {
                result == null -> Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                chapters.isEmpty() -> TextButton(onClick = { retry++ }) { Text("重试加载章节") }
            }
        }
    }
    val chapter = chapters.firstOrNull { it.id == chapterMenuId }
    if (chapter != null) {
        ChapterSheet(
            book, chapter.id, chapter.position, reader,
            onDismiss = { chapterMenuId = null },
            onSelect = { requestedChapterId = it.id; chapterMenuId = null },
            onRead = { chapterMenuId = null; reader.openChapter(it.id) },
            onOffline = if (book.isWebDav) null else { chapter ->
                chapterMenuId = null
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

private const val FAST_ROW_INTERVAL_MS = 160L

private data class PreviewPosition(val chapterId: String, val firstPage: Int?) {
    companion object {
        fun fromKey(key: Any): PreviewPosition? {
            val parts = (key as? String)?.split(':', limit = 2) ?: return null
            if (parts.size != 2) return null
            return PreviewPosition(parts[1], parts[0].toIntOrNull())
        }
    }
}

private data class PreviewCheck(val chapterId: String, val sourceVersion: String?)

private class PreviewSection(
    val chapter: ChapterSummary,
    val headerIndex: Int,
    val columns: Int,
    val check: PreviewCheck?,
    val availability: Result<Boolean>?,
) {
    val pageCount = if (chapter.isIndexed && (check == null || availability?.getOrNull() == true)) chapter.pageCount else 0
    val rowCount = if (pageCount == 0) 0 else (pageCount - 1) / columns + 1

    fun indexOf(page: Int?): Int =
        if (page == null || pageCount == 0) headerIndex else headerIndex + 1 + page.coerceIn(0, pageCount - 1) / columns
}

@Composable
private fun BookPreviewGrid(
    book: BookSummary,
    chapters: List<ChapterSummary>,
    reader: ReaderViewModel,
    covers: ImageLoader,
    requestedChapterId: String?,
    onJumpHandled: () -> Unit,
    onChapterList: (String) -> Unit,
    overview: @Composable () -> Unit,
) {
    val listState = remember { LazyListState() }
    val checks = remember(book.indexedAt, reader.offlineRevision) { mutableStateMapOf<PreviewCheck, Result<Boolean>>() }
    val chapterPages = remember { mutableStateMapOf<String, PreviewItems<LibraryPage>>() }
    var deferGridLoads by remember { mutableStateOf(false) }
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
    val visiblePages by remember(listState) {
        derivedStateOf(structuralEqualityPolicy()) {
            listState.layoutInfo.visibleItemsInfo.mapNotNull { PreviewPosition.fromKey(it.key) }
                .groupBy({ it.chapterId }, { it.firstPage ?: 0 })
                .mapValues { (_, pages) -> pages.first()..pages.last() }
        }
    }
    var anchorKey by rememberSaveable { mutableStateOf<String?>(null) }
    var sourceKey by rememberSaveable { mutableStateOf<String?>(null) }
    var anchorOffset by rememberSaveable { mutableIntStateOf(0) }
    var anchorColumns by rememberSaveable { mutableIntStateOf(0) }
    BoxWithConstraints(Modifier.widthIn(max = 900.dp).fillMaxSize()) {
        val columns = ((maxWidth - 22.dp) / 142.dp).toInt().coerceAtLeast(3)
        val availability = checks.toMap()
        val sections = remember(chapters, columns, availability) {
            var index = 1
            chapters.associate { chapter ->
                val isArchive = chapter.isRemote && ArchiveLocation.fromChapterId(chapter.id) != null
                val needsArchiveCheck = isArchive && chapter.isIndexed
                val needsImageListing = chapter.isRemote && !isArchive && !chapter.isIndexed
                val needsCheck = needsArchiveCheck || needsImageListing
                val check = if (needsCheck) PreviewCheck(chapter.id, chapter.sourceVersion) else null
                val section = PreviewSection(chapter, index, columns, check, check?.let(availability::get))
                index += section.rowCount + 1
                chapter.id to section
            }
        }
        val currentSections by rememberUpdatedState(sections)
        val hasChapters = sections.isNotEmpty()
        LaunchedEffect(listState, book.indexedAt, columns, hasChapters) {
            if (!hasChapters) return@LaunchedEffect
            val anchor = anchorKey?.let(PreviewPosition::fromKey)
            val section = anchor?.chapterId?.let(currentSections::get)
            val check = section?.check
            if (anchor?.firstPage != null && section != null && check != null && section.availability == null) {
                checks[check] = readPreview { reader.canPreviewChapter(book, section.chapter) }
                snapshotFlow {
                    val current = currentSections[check.chapterId]
                    current?.check == check && current.availability == null
                }.first { !it }
            }
            val restoredSection = anchor?.chapterId?.let(currentSections::get)
            val restoredPage = sourceKey?.let { pageKey ->
                restoredSection?.let {
                    readPreview { reader.previewPagePosition(book.id, it.chapter.id, pageKey) }.getOrNull()
                }
            } ?: anchor?.firstPage
            if (anchorKey != null) {
                val columnsChanged = anchorColumns != columns
                val pageUnavailable = restoredPage != null && (restoredSection == null || restoredSection.pageCount == 0)
                val offset = if (columnsChanged || pageUnavailable) 0 else anchorOffset
                listState.scrollToItem(restoredSection?.indexOf(restoredPage) ?: 0, offset)
            }
            anchorColumns = columns
            snapshotFlow {
                val firstIndex = listState.firstVisibleItemIndex
                val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == firstIndex }
                val itemPosition = item?.let { PreviewPosition.fromKey(it.key) }
                val page = itemPosition?.firstPage?.let { chapterPages[itemPosition.chapterId]?.entries?.get(it) }
                Triple(item?.key as? String, page?.sourceKey, listState.firstVisibleItemScrollOffset)
            }.collect { (key, pageKey, offset) ->
                if (key != null) {
                    if (key != anchorKey || pageKey != null) sourceKey = pageKey
                    anchorKey = key
                    anchorOffset = offset
                }
            }
        }
        LaunchedEffect(requestedChapterId, hasChapters) {
            if (requestedChapterId == null || !hasChapters) return@LaunchedEffect
            currentSections[requestedChapterId]?.let { listState.scrollToItem(it.headerIndex) }
            onJumpHandled()
        }
        PreviewSectionLoads(book, sections, checks, chapterPages, reader, { visiblePages }, { deferGridLoads })

        val textMeasurer = rememberTextMeasurer()
        val labelStyle = MaterialTheme.typography.bodyMedium
        val digits = remember(textMeasurer, labelStyle) {
            List(10) { textMeasurer.measure(it.toString(), labelStyle, maxLines = 1) }
        }
        val labelSpace = with(LocalDensity.current) { digits.first().size.height.toDp() } + 5.dp
        val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
        val currentColor = MaterialTheme.colorScheme.primary
        val rowCount = sections.values.lastOrNull()?.let { it.headerIndex + it.rowCount + 1 } ?: 1
        LazyColumn(
            state = listState, modifier = Modifier.fillMaxSize().semantics {
                collectionInfo = CollectionInfo(rowCount, columns)
            },
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "book", contentType = "overview") {
                Column(Modifier.fillMaxWidth().semantics {
                    collectionItemInfo = CollectionItemInfo(0, 1, 0, columns)
                }, verticalArrangement = Arrangement.spacedBy(14.dp), content = { overview() })
            }
            for ((chapterId, section) in sections) {
                val chapter = section.chapter
                item(key = "chapter:$chapterId", contentType = "chapter") {
                    Column(Modifier.fillMaxWidth().semantics {
                        collectionItemInfo = CollectionItemInfo(section.headerIndex, 1, 0, columns)
                    }) {
                        ChapterPreviewHeader(book, section, reader, onChapterList = { onChapterList(chapterId) },
                            onRetry = { section.check?.let(checks::remove) },
                            pages = chapterPages[chapterId])
                    }
                }
                items(section.rowCount, key = { "${it * columns}:$chapterId" }, contentType = { "pages" }) { row ->
                    val start = row * columns
                    val size = minOf(columns, section.pageCount - start)
                    val pages = chapterPages[chapterId]
                    // Rows retain their tiles when a metadata window for another chapter changes.
                    val rowPages = remember(pages, start, size) {
                        derivedStateOf(structuralEqualityPolicy()) { List(size) { pages?.entries?.get(start + it) } }
                    }.value
                    val numbers = remember(start, size) { List(size) { (start + it + 1).toString() } }
                    val labels = Modifier.drawPageNumbers(
                        numbers, digits, columns, chapter.lastPageNumber?.minus(start + 1), labelColor, currentColor,
                    )
                    Row(Modifier.fillMaxWidth().then(labels), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (column in 0 until columns) {
                            if (column >= size) {
                                Spacer(Modifier.weight(1f))
                            } else {
                                val page = rowPages[column]
                                val number = start + column + 1
                                PageTile(
                                    page, number, chapter.lastPageNumber == number, book.indexedAt, covers,
                                    modifier = Modifier.weight(1f).semantics {
                                        collectionItemInfo = CollectionItemInfo(section.headerIndex + row + 1, 1, column, 1)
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
}

@Composable
private fun PreviewSectionLoads(
    book: BookSummary,
    currentSections: Map<String, PreviewSection>,
    checks: MutableMap<PreviewCheck, Result<Boolean>>,
    chapterPages: MutableMap<String, PreviewItems<LibraryPage>>,
    reader: ReaderViewModel,
    visiblePages: () -> Map<String, IntRange>,
    deferGridLoads: () -> Boolean,
) {
    val visible by rememberUpdatedState(visiblePages)
    val visibleChapters by remember {
        derivedStateOf(structuralEqualityPolicy()) { visible().keys }
    }
    for (id in visibleChapters) {
        val section = currentSections[id] ?: continue
        key(id, book.indexedAt, section.chapter.sourceVersion) {
            val check = section.check
            if (check != null && section.availability == null) {
                LaunchedEffect(check, checks) {
                    checks[check] = readPreview { reader.canPreviewChapter(book, section.chapter) }
                }
            }
            if (section.pageCount > 0) {
                val pages = rememberPreviewItems(
                    section.pageCount, blockSize = section.columns * 4, position = LibraryPage::position,
                    visibleRange = {
                        if (deferGridLoads()) null else visible()[id]?.let { it.first..(it.last + section.columns - 1) }
                    },
                    load = { start, end -> reader.previewPages(book.id, id, start, end) },
                )
                DisposableEffect(pages) {
                    chapterPages[id] = pages
                    onDispose { if (chapterPages[id] === pages) chapterPages.remove(id) }
                }
            }
        }
    }
}

@Composable
private fun ChapterPreviewHeader(
    book: BookSummary,
    section: PreviewSection,
    reader: ReaderViewModel,
    onChapterList: () -> Unit,
    onRetry: () -> Unit,
    pages: PreviewItems<LibraryPage>?,
) {
    val chapter = section.chapter
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(chapter.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            MutedText(if (chapter.isIndexed) "${chapter.pageCount} 页" else "页数待统计")
        }
        if (book.chapterCount > 1 || chapter.isRemote) {
            TextButton(onClick = onChapterList) { Text("章节") }
        }
    }
    val waitingForPreview = section.check != null && section.availability == null
    val needsDownload = section.availability?.getOrNull() == false
    when {
        waitingForPreview -> MutedText("正在加载本章预览…")
        section.availability?.isFailure == true -> TextButton(onClick = onRetry) { Text("重试加载本章预览") }
        book.isWebDav && needsDownload -> MutedText("保存离线后可预览本章")
        !chapter.isIndexed || needsDownload -> Button(onClick = { reader.loadChapterPreview(book.id, chapter.id) }) {
            Text(if (needsDownload) "下载后预览" else "加载本章预览")
        }
        pages?.failed == true -> TextButton(onClick = { pages.retry++ }) { Text("重试加载页图") }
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
