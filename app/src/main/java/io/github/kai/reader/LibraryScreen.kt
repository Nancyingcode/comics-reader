package io.github.kai.reader

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader

private const val SEARCH_ACTION_FADE_MS = 120
private const val LIBRARY_TAB_COLOR_MS = 140

private val LibraryQuerySaver = Saver<TextFieldValue, Any>(
    save = { value -> with(TextFieldValue.Saver) { save(value) } },
    restore = { value ->
        // An activity saved by the previous search field only has the query text.
        if (value is String) TextFieldValue(value, TextRange(value.length)) else TextFieldValue.Saver.restore(value)
    },
)

private enum class LibraryTab(val label: String, val icon: Int) {
    Home("首页", R.drawable.ic_library_home),
    Shelf("书架", R.drawable.ic_library_shelf),
}

private enum class LibraryFilter(val label: String) {
    All("全部"), FavoriteUnread("收藏且未读"), FavoriteRead("收藏且已读");

    fun matches(book: BookSummary): Boolean = when (this) {
        All -> true
        FavoriteUnread -> book.isFavorite && book.lastReadAt == null
        FavoriteRead -> book.isFavorite && book.lastReadAt != null
    }
}

private val LibraryFilterSaver = Saver<LibraryFilter, Any>(
    save = { it.name },
    restore = { saved ->
        // The 0.4.2 host can restore its Boolean unread filter after the patch loads.
        when (saved) {
            true -> LibraryFilter.FavoriteUnread
            false -> LibraryFilter.All
            else -> LibraryFilter.entries.find { it.name == saved } ?: LibraryFilter.All
        }
    },
)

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
    var visitedTabs by remember { mutableStateOf(listOf(tab)) }
    var query by rememberSaveable(stateSaver = LibraryQuerySaver) { mutableStateOf(TextFieldValue()) }
    val tabState = rememberSaveableStateHolder()
    val searchFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    var searchFocused by remember { mutableStateOf(false) }
    var restoreSearchFocus by remember { mutableStateOf(false) }
    fun selectTab(target: LibraryTab) {
        if (target == tab) return
        if (tab == LibraryTab.Home && searchFocused) {
            // The retained search field must release keyboard input while its page is hidden.
            restoreSearchFocus = true
            focusManager.clearFocus()
        }
        if (target !in visitedTabs) visitedTabs = visitedTabs + target
        tab = target
    }
    LaunchedEffect(tab, restoreSearchFocus) {
        if (tab == LibraryTab.Home && restoreSearchFocus) {
            searchFocusRequester.requestFocus()
            restoreSearchFocus = false
        }
    }
    BackHandler(enabled = tab == LibraryTab.Shelf || query.text.isNotEmpty()) {
        if (tab == LibraryTab.Shelf) selectTab(LibraryTab.Home) else query = TextFieldValue()
    }

    Column(Modifier.fillMaxSize()) {
        RetainedLibraryPages(visitedTabs, { tab }, Modifier.fillMaxWidth().weight(1f)) { page ->
            tabState.SaveableStateProvider(page.name) {
                when (page) {
                    LibraryTab.Home -> HomeScreen(
                        reader, covers, query, { query = it },
                        onDirectory, onArchive, onWebDav, onHttps, onClearCache, onBookActions,
                        searchFocusRequester = searchFocusRequester,
                        onSearchFocusChanged = { searchFocused = it },
                        isActive = { tab == LibraryTab.Home },
                    )
                    LibraryTab.Shelf -> BookshelfScreen(
                        reader, covers, onBookActions, onBackToHome = { selectTab(LibraryTab.Home) },
                        isActive = { tab == LibraryTab.Shelf },
                    )
                }
            }
        }
        LibraryNavigation(tab, onSelect = ::selectTab)
    }
}

@Composable
private fun HomeScreen(
    reader: ReaderViewModel,
    covers: ImageLoader,
    query: TextFieldValue,
    onQueryChange: (TextFieldValue) -> Unit,
    onDirectory: () -> Unit,
    onArchive: () -> Unit,
    onWebDav: () -> Unit,
    onHttps: () -> Unit,
    onClearCache: () -> Unit,
    onBookActions: (String) -> Unit,
    searchFocusRequester: FocusRequester,
    onSearchFocusChanged: (Boolean) -> Unit,
    isActive: () -> Boolean,
) {
    val search = query.text.trim()
    val context = LocalContext.current
    val updateUrl = stringResource(R.string.kai_ota_query_url)
    val lanPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) ReaderUpdates.check(context) else ReaderUpdates.localNetworkDenied()
    }
    val updateStatus by ReaderUpdates.status.collectAsState()
    if (updateStatus != null && isActive()) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = ReaderUpdates::dismiss,
            title = { Text("阅读器热更新") },
            text = { Text(updateStatus.orEmpty()) },
            confirmButton = { androidx.compose.material3.TextButton(onClick = ReaderUpdates::dismiss) { Text("关闭") } },
        )
    }
    val books = reader.books
    var filter by rememberSaveable(stateSaver = LibraryFilterSaver) { mutableStateOf(LibraryFilter.All) }
    val visibleBooks = remember(books, search, filter) {
        books.filter { book -> filter.matches(book) && book.name.contains(search, ignoreCase = true) }
    }
    val recent = books.firstOrNull { it.lastReadAt != null }
    val showResume = recent != null && search.isEmpty() && filter == LibraryFilter.All
    Column(Modifier.fillMaxSize()) {
        LibrarySearchBar(
            query, onQueryChange, onDirectory, onArchive, onWebDav, onHttps, searchFocusRequester, onSearchFocusChanged,
            isActive,
        )
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val title = when {
                filter != LibraryFilter.All -> filter.label
                search.isNotEmpty() -> "搜索结果"
                else -> "全部"
            }
            Text(title, style = MaterialTheme.typography.titleLarge)
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainer) {
                Text(
                    visibleBooks.size.toString(), Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            Spacer(Modifier.weight(1f))
            Box {
                val active = isActive()
                var showMore by remember(active) { mutableStateOf(false) }
                IconButton(onClick = { showMore = true }) {
                    Icon(painterResource(R.drawable.ic_library_more), contentDescription = "更多操作")
                }
                if (active) {
                    DropdownMenu(expanded = showMore, onDismissRequest = { showMore = false }) {
                        for (option in listOf(LibraryFilter.FavoriteUnread, LibraryFilter.FavoriteRead)) {
                            val selected = filter == option
                            DropdownMenuItem(text = { Text(if (selected) "显示全部" else option.label) }, onClick = {
                                filter = if (selected) LibraryFilter.All else option
                                showMore = false
                            })
                        }
                        if (updateUrl.isNotBlank()) {
                            DropdownMenuItem(text = { Text("检查热更新") }, onClick = {
                                showMore = false
                                val lanUpdate = android.net.Uri.parse(updateUrl).host?.endsWith(".local") == true
                                if (Build.VERSION.SDK_INT >= 37 && lanUpdate &&
                                    context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
                                    lanPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                                } else {
                                    ReaderUpdates.check(context)
                                }
                            })
                        }
                        DropdownMenuItem(text = { Text("清理阅读缓存") }, onClick = {
                            showMore = false
                            onClearCache()
                        })
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when {
                visibleBooks.isNotEmpty() -> key(search) {
                    LibraryBookGrid(
                        visibleBooks, covers, reader::selectBook, onBookActions,
                        isActive = isActive,
                        contentPadding = PaddingValues(
                            start = 16.dp, end = 16.dp, top = 4.dp, bottom = if (showResume) 72.dp else 16.dp,
                        ),
                    )
                }
                reader.libraryLoading -> LibraryEmptyState("正在读取书库…", loading = true)
                search.isNotEmpty() -> LibraryEmptyState("没有找到匹配的图书")
                filter != LibraryFilter.All -> LibraryEmptyState("没有${filter.label}的图书")
                else -> LibraryEmptyState("还没有图书", "点击右上角的导入图标添加漫画")
            }
            AnimatedSearchAction(
                visible = showResume,
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            ) {
                FloatingActionButton(
                    onClick = { if (showResume) recent?.let { reader.resumeBook(it.id) } },
                    modifier = Modifier.hideExitingAction(showResume),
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
    query: TextFieldValue,
    onQueryChange: (TextFieldValue) -> Unit,
    onDirectory: () -> Unit,
    onArchive: () -> Unit,
    onWebDav: () -> Unit,
    onHttps: () -> Unit,
    searchFocusRequester: FocusRequester,
    onSearchFocusChanged: (Boolean) -> Unit,
    isActive: () -> Boolean,
) {
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    val showClear = query.text.isNotEmpty()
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
                modifier = Modifier.weight(1f).focusRequester(searchFocusRequester)
                    .onFocusChanged { onSearchFocusChanged(it.isFocused) }
                    .semantics { contentDescription = "搜索图书" },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                decorationBox = { input ->
                    Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                        if (query.text.isEmpty()) Text("搜索", color = colors.onSurfaceVariant)
                        input()
                    }
                },
            )
            AnimatedSearchAction(visible = showClear) {
                IconButton(
                    onClick = { onQueryChange(TextFieldValue()) }, enabled = showClear,
                    modifier = Modifier.hideExitingAction(showClear),
                ) {
                    Icon(painterResource(R.drawable.ic_library_clear), contentDescription = "清除搜索")
                }
            }
            Box {
                val active = isActive()
                var showImport by remember(active) { mutableStateOf(false) }
                IconButton(onClick = {
                    focus.clearFocus()
                    showImport = true
                }) {
                    Icon(
                        painterResource(R.drawable.ic_library_import), contentDescription = "导入图书",
                    tint = colors.primary,
                    )
                }
                if (active) {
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
}

@Composable
private fun AnimatedSearchAction(visible: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(SEARCH_ACTION_FADE_MS)),
        exit = fadeOut(tween(SEARCH_ACTION_FADE_MS)),
    ) {
        content()
    }
}

private fun Modifier.hideExitingAction(visible: Boolean): Modifier =
    if (visible) this else focusProperties { canFocus = false }.clearAndSetSemantics { hideFromAccessibility() }

@Composable
internal fun LibraryBookGrid(
    books: List<BookSummary>,
    covers: ImageLoader,
    onSelect: (String) -> Unit,
    onBookActions: (String) -> Unit,
    isActive: () -> Boolean,
    contentPadding: PaddingValues = PaddingValues(16.dp),
) {
    val state = rememberLazyGridState()
    StopScrollWhenHidden(state, isActive)
    LazyVerticalGrid(
        columns = GridCells.Adaptive(132.dp),
        state = state,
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
                    Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (book.isWebDav) {
                            Icon(painterResource(R.drawable.ic_dav_cloud), "WebDAV", Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.primary)
                        }
                        Text(book.name, style = MaterialTheme.typography.labelLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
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
                    Box(
                        Modifier.weight(1f).heightIn(min = 56.dp).selectable(
                            selected = selected, onClick = { onSelect(item) }, role = Role.Tab,
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        val tint = animateColorAsState(
                            if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                            tween(LIBRARY_TAB_COLOR_MS), label = "Library tab content",
                        )
                        val highlight = animateColorAsState(
                            if (selected) colors.primaryContainer else colors.primaryContainer.copy(alpha = 0f),
                            tween(LIBRARY_TAB_COLOR_MS), label = "Library tab highlight",
                        )
                        Row(
                            Modifier.drawBehind {
                                // Color animation only invalidates the paint of the tab.
                                val radius = minOf(size.width, size.height) / 2
                                drawRoundRect(highlight.value, cornerRadius = CornerRadius(radius))
                            }.padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Icon(
                                painterResource(item.icon), contentDescription = null,
                                modifier = Modifier.size(20.dp), tint = { tint.value },
                            )
                            BasicText(item.label, style = MaterialTheme.typography.labelLarge, color = { tint.value })
                        }
                    }
                }
            }
        }
    }
}
