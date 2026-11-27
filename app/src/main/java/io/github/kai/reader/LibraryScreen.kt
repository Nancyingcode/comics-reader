package io.github.kai.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader

private enum class LibraryTab(val label: String, val icon: Int) {
    Home("首页", R.drawable.ic_library_home),
    Shelf("书架", R.drawable.ic_library_shelf),
}

@Composable
internal fun LibraryScreen(
    reader: ReaderViewModel,
    covers: ImageLoader,
    onDirectory: () -> Unit,
    onArchive: () -> Unit,
    onWebDav: () -> Unit,
    onHttps: () -> Unit,
    onClearCache: () -> Unit,
    onBookActions: (String) -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(LibraryTab.Home) }
    var query by rememberSaveable { mutableStateOf("") }
    val tabState = rememberSaveableStateHolder()
    BackHandler(enabled = tab == LibraryTab.Shelf || query.isNotEmpty()) {
        if (tab == LibraryTab.Shelf) tab = LibraryTab.Home else query = ""
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().weight(1f)) {
            tabState.SaveableStateProvider(tab.name) {
                when (tab) {
                    LibraryTab.Home -> HomeScreen(
                        reader, covers, query, { query = it },
                        onDirectory, onArchive, onWebDav, onHttps, onClearCache, onBookActions,
                    )
                    LibraryTab.Shelf -> BookshelfScreen(reader, covers, onBookActions)
                }
            }
        }
        LibraryNavigation(tab, onSelect = { tab = it })
    }
}

@Composable
private fun HomeScreen(
    reader: ReaderViewModel,
    covers: ImageLoader,
    query: String,
    onQueryChange: (String) -> Unit,
    onDirectory: () -> Unit,
    onArchive: () -> Unit,
    onWebDav: () -> Unit,
    onHttps: () -> Unit,
    onClearCache: () -> Unit,
    onBookActions: (String) -> Unit,
) {
    val search = query.trim()
    val books = reader.books
    val visibleBooks = remember(books, search) {
        if (search.isEmpty()) books else books.filter { it.name.contains(search, ignoreCase = true) }
    }
    val recent = books.firstOrNull { it.lastReadAt != null }.takeIf { search.isEmpty() }
    var showMore by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        LibrarySearchBar(query, onQueryChange, onDirectory, onArchive, onWebDav, onHttps)
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (search.isEmpty()) "全部" else "搜索结果", style = MaterialTheme.typography.titleLarge)
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainer) {
                Text(
                    visibleBooks.size.toString(), Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            Spacer(Modifier.weight(1f))
            Box {
                IconButton(onClick = { showMore = true }) {
                    Icon(painterResource(R.drawable.ic_library_more), contentDescription = "更多操作")
                }
                DropdownMenu(expanded = showMore, onDismissRequest = { showMore = false }) {
                    DropdownMenuItem(text = { Text("清理阅读缓存") }, onClick = {
                        showMore = false
                        onClearCache()
                    })
                }
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when {
                visibleBooks.isNotEmpty() -> key(search) {
                    LibraryBookGrid(
                        visibleBooks, covers, reader::selectBook, onBookActions,
                        contentPadding = PaddingValues(
                            start = 16.dp, end = 16.dp, top = 4.dp, bottom = if (recent == null) 16.dp else 72.dp,
                        ),
                    )
                }
                reader.libraryLoading -> LibraryEmptyState("正在读取书库…", loading = true)
                search.isNotEmpty() -> LibraryEmptyState("没有找到匹配的图书")
                else -> LibraryEmptyState("还没有图书", "点击右上角的导入图标添加漫画")
            }
            if (recent != null) {
                FloatingActionButton(
                    onClick = { reader.resumeBook(recent.id) },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Icon(painterResource(R.drawable.ic_library_resume), contentDescription = "继续阅读")
                }
            }
        }
    }
}

@Composable
private fun LibrarySearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onDirectory: () -> Unit,
    onArchive: () -> Unit,
    onWebDav: () -> Unit,
    onHttps: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    var showImport by remember { mutableStateOf(false) }
    val sources = listOf("目录" to onDirectory, "压缩包" to onArchive, "WebDAV" to onWebDav, "HTTPS 直链" to onHttps)
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        shape = CircleShape,
        color = colors.surfaceContainer,
    ) {
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painterResource(R.drawable.ic_library_search), contentDescription = null,
                modifier = Modifier.padding(start = 12.dp, end = 10.dp).size(22.dp),
                tint = colors.onSurfaceVariant,
            )
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                modifier = Modifier.weight(1f).semantics { contentDescription = "搜索图书" },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                decorationBox = { input ->
                    Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) Text("搜索", color = colors.onSurfaceVariant)
                        input()
                    }
                },
            )
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(painterResource(R.drawable.ic_library_clear), contentDescription = "清除搜索")
                }
            }
            Box {
                IconButton(onClick = {
                    focus.clearFocus()
                    showImport = true
                }) {
                    Icon(
                        painterResource(R.drawable.ic_library_import), contentDescription = "导入图书",
                    tint = colors.primary,
                    )
                }
                DropdownMenu(expanded = showImport, onDismissRequest = { showImport = false }) {
                    sources.forEach { (label, onImport) ->
                        DropdownMenuItem(text = { Text(label) }, onClick = {
                            showImport = false
                            onImport()
                        })
                    }
                }
            }
        }
    }
}

@Composable
internal fun LibraryBookGrid(
    books: List<BookSummary>,
    covers: ImageLoader,
    onSelect: (String) -> Unit,
    onBookActions: (String) -> Unit,
    contentPadding: PaddingValues = PaddingValues(16.dp),
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(132.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(books, key = { it.id }) { book ->
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(10.dp)) {
                Column(
                    Modifier.combinedClickable(
                        onClick = { onSelect(book.id) },
                        onLongClick = { onBookActions(book.id) },
                        onLongClickLabel = "图书操作",
                    ),
                ) {
                    BookCover(book, covers, Modifier.fillMaxWidth().aspectRatio(0.69f), ContentScale.Crop)
                    Text(
                        book.name, Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
internal fun LibraryEmptyState(title: String, hint: String? = null, loading: Boolean = false) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (loading) CircularProgressIndicator(Modifier.size(28.dp))
            Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            if (hint != null) {
                Text(hint, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun LibraryNavigation(tab: LibraryTab, onSelect: (LibraryTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surfaceContainerLow) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Row(Modifier.widthIn(max = 440.dp).fillMaxWidth().selectableGroup()) {
                LibraryTab.entries.forEach { item ->
                    val selected = item == tab
                    val tint = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant
                    Box(
                        Modifier.weight(1f).heightIn(min = 56.dp).selectable(
                            selected = selected, onClick = { onSelect(item) }, role = Role.Tab,
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            Modifier.background(if (selected) colors.primaryContainer else Color.Transparent, CircleShape)
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Icon(painterResource(item.icon), contentDescription = null, modifier = Modifier.size(20.dp), tint = tint)
                            Text(item.label, color = tint, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}
