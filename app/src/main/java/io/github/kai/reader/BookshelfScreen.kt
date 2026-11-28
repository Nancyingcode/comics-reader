package io.github.kai.reader

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.ImageLoader

private enum class ShelfSection(val label: String) {
    History("历史浏览"),
    Favorites("收藏"),
    Bookshelves("我的书架"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BookshelfScreen(
    reader: ReaderViewModel,
    covers: ImageLoader,
    onBookActions: (String) -> Unit,
    onBackToHome: () -> Unit,
    isActive: () -> Boolean,
) {
    var section by rememberSaveable { mutableStateOf(ShelfSection.History) }
    var visitedSections by remember { mutableStateOf(listOf(section)) }
    val sections = rememberSaveableStateHolder()
    Column(Modifier.fillMaxSize()) {
        Text(
            "书架", Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
            style = MaterialTheme.typography.headlineSmall,
        )
        SecondaryTabRow(selectedTabIndex = section.ordinal) {
            ShelfSection.entries.forEach { item ->
                Tab(
                    selected = section == item,
                    onClick = {
                        if (item !in visitedSections) visitedSections = visitedSections + item
                        section = item
                    },
                    text = { Text(item.label) },
                )
            }
        }
        RetainedLibraryPages(visitedSections, { section }, Modifier.fillMaxWidth().weight(1f)) { page ->
            sections.SaveableStateProvider(page.name) {
                when (page) {
                    ShelfSection.History -> BrowsingHistory(reader, covers, onBookActions) {
                        isActive() && section == ShelfSection.History
                    }
                    ShelfSection.Favorites -> FavoriteBooks(reader, covers, onBookActions) {
                        isActive() && section == ShelfSection.Favorites
                    }
                    ShelfSection.Bookshelves -> UserBookshelves(
                        reader, covers, onBookActions, onBackToHome,
                        isActive = { isActive() && section == ShelfSection.Bookshelves },
                    )
                }
            }
        }
    }
}

@Composable
private fun BrowsingHistory(
    reader: ReaderViewModel,
    covers: ImageLoader,
    onBookActions: (String) -> Unit,
    isActive: () -> Boolean,
) {
    val books = reader.books
    val history = remember(books) { books.filter { it.lastReadAt != null } }
    if (history.isEmpty()) {
        if (reader.libraryLoading) LibraryEmptyState("正在读取浏览历史…", loading = true)
        else LibraryEmptyState("暂无浏览历史", "阅读过的图书会显示在这里")
        return
    }

    val state = rememberLazyListState()
    StopScrollWhenHidden(state, isActive)
    LazyColumn(
        Modifier.fillMaxSize(),
        state = state,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
    ) {
        items(history, key = { it.id }) { book ->
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    Modifier.weight(1f).combinedClickable(
                        onClick = { reader.selectBook(book.id) },
                        onLongClick = { onBookActions(book.id) },
                        onLongClickLabel = "图书操作",
                    ).padding(vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BookCover(book, covers, Modifier.width(46.dp).aspectRatio(0.72f))
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            book.name, style = MaterialTheme.typography.titleMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        ReadingCaption(book)
                    }
                }
                TextButton(onClick = { reader.resumeBook(book.id) }) { Text("继续阅读") }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun FavoriteBooks(
    reader: ReaderViewModel,
    covers: ImageLoader,
    onBookActions: (String) -> Unit,
    isActive: () -> Boolean,
) {
    val books = reader.books
    val favorites = remember(books) { books.filter { it.isFavorite } }
    when {
        favorites.isNotEmpty() -> LibraryBookGrid(favorites, covers, reader::selectBook, onBookActions, isActive)
        reader.libraryLoading -> LibraryEmptyState("正在读取收藏…", loading = true)
        else -> LibraryEmptyState("还没有收藏", "在图书详情中点「收藏」")
    }
}

@Composable
private fun UserBookshelves(
    reader: ReaderViewModel,
    covers: ImageLoader,
    onBookActions: (String) -> Unit,
    onBackToHome: () -> Unit,
    isActive: () -> Boolean,
) {
    var openShelfId by rememberSaveable { mutableStateOf<Long?>(null) }
    var creatingShelf by rememberSaveable { mutableStateOf(false) }
    var renamingShelfId by rememberSaveable { mutableStateOf<Long?>(null) }
    var deletingShelfId by rememberSaveable { mutableStateOf<Long?>(null) }
    val shelfStates = rememberSaveableStateHolder()
    val shelves = reader.bookshelves
    if (shelves == null) {
        LibraryEmptyState("正在读取我的书架…", loading = true)
        return
    }

    val currentShelf = shelves.firstOrNull { it.id == openShelfId }
    val active = isActive()
    BackHandler(enabled = active) {
        // An immediate back reads the requested shelf even before its content has been composed.
        if (isActive() && shelves.any { it.id == openShelfId }) openShelfId = null else onBackToHome()
    }
    val targetDepth = if (currentShelf == null) 0f else 1f
    val depth = animateFloatAsState(targetDepth, tween(160), label = "Bookshelf depth")
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else -1f
    Box(
        Modifier.fillMaxSize().clipToBounds().graphicsLayer {
            // The destination handles touches immediately while the previous list's scroll state is saved.
            translationX = (targetDepth - depth.value) * 12.dp.toPx() * direction
        },
    ) {
        shelfStates.SaveableStateProvider(currentShelf?.id ?: "shelf-list") {
            if (currentShelf == null) {
                BookshelfList(
                    shelves, !reader.editingLibrary, { creatingShelf = true }, onOpen = { openShelfId = it },
                    isActive = isActive,
                )
            } else {
                BookshelfContents(
                    currentShelf, reader.books, covers, onBack = { openShelfId = null },
                    onRename = { renamingShelfId = currentShelf.id }, onDelete = { deletingShelfId = currentShelf.id },
                    onSelect = reader::selectBook, onBookActions = onBookActions, isActive = isActive,
                )
            }
        }
    }

    if (!active) return
    if (creatingShelf) {
        BookshelfNameDialog(saving = reader.editingLibrary, onDismiss = { creatingShelf = false }) { name ->
            reader.createBookshelf(name) { creatingShelf = false }
        }
    }
    shelves.firstOrNull { it.id == renamingShelfId }?.let { shelf ->
        BookshelfNameDialog(shelf, reader.editingLibrary, onDismiss = { renamingShelfId = null }) { name ->
            reader.renameBookshelf(shelf.id, name) { renamingShelfId = null }
        }
    }
    shelves.firstOrNull { it.id == deletingShelfId }?.let { shelf ->
        AlertDialog(
            onDismissRequest = { if (!reader.editingLibrary) deletingShelfId = null },
            title = { Text("删除书架") },
            text = { Text("删除「${shelf.name}」和其中的分类记录？") },
            confirmButton = {
                TextButton(enabled = !reader.editingLibrary, onClick = {
                    reader.deleteBookshelf(shelf.id) {
                        shelfStates.removeState(shelf.id)
                        openShelfId = null
                        deletingShelfId = null
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(enabled = !reader.editingLibrary, onClick = { deletingShelfId = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun BookshelfList(
    shelves: List<Bookshelf>,
    canCreate: Boolean,
    onCreate: () -> Unit,
    onOpen: (Long) -> Unit,
    isActive: () -> Boolean,
) {
    Column(Modifier.fillMaxSize()) {
        TextButton(onClick = onCreate, enabled = canCreate, modifier = Modifier.align(Alignment.End).padding(end = 8.dp)) {
            Text("新建书架")
        }
        if (shelves.isEmpty()) {
            LibraryEmptyState("还没有自定义书架", "创建书架，把图书按主题归类")
        } else {
            val state = rememberLazyListState()
            StopScrollWhenHidden(state, isActive)
            LazyColumn(
                Modifier.fillMaxSize(),
                state = state,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(shelves, key = { it.id }) { shelf ->
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Row(
                            Modifier.fillMaxWidth().clickable { onOpen(shelf.id) }.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(painterResource(R.drawable.ic_library_shelf), contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary)
                            Text(
                                shelf.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                            Text("${shelf.bookIds.size} 本", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BookshelfContents(
    shelf: Bookshelf,
    books: List<BookSummary>,
    covers: ImageLoader,
    onBack: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onSelect: (String) -> Unit,
    onBookActions: (String) -> Unit,
    isActive: () -> Boolean,
) {
    val members = remember(shelf.bookIds) { shelf.bookIds.toHashSet() }
    val visibleBooks = remember(books, members) { books.filter { it.id in members } }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(painterResource(R.drawable.ic_library_back), contentDescription = "返回我的书架")
            }
            Text(
                shelf.name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Box {
                val active = isActive()
                var showMore by remember(active) { mutableStateOf(false) }
                IconButton(onClick = { showMore = true }) {
                    Icon(painterResource(R.drawable.ic_library_more), contentDescription = "书架操作")
                }
                if (active) {
                    DropdownMenu(expanded = showMore, onDismissRequest = { showMore = false }) {
                        DropdownMenuItem(text = { Text("重命名") }, onClick = {
                            showMore = false
                            onRename()
                        })
                        DropdownMenuItem(text = { Text("删除书架") }, onClick = {
                            showMore = false
                            onDelete()
                        })
                    }
                }
            }
        }
        if (visibleBooks.isEmpty()) {
            LibraryEmptyState("这个书架是空的", "在图书详情中点「加入书架」")
        } else {
            LibraryBookGrid(visibleBooks, covers, onSelect, onBookActions, isActive)
        }
    }
}
