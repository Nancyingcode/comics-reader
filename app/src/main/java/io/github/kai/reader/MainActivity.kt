package io.github.kai.reader

import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.areNavigationBarsVisible
import androidx.compose.foundation.layout.areStatusBarsVisible
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

private const val SYSTEM_BARS_HIDE_DELAY_MS = 3_000L

class MainActivity : ComponentActivity() {
    private val reader by lazy { ViewModelProvider(this)[ReaderViewModel::class.java] }
    private val display by lazy { ViewModelProvider(this)[AppearanceViewModel::class.java] }
    private val directoryPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        importSelection(it, isArchive = false)
    }
    private val archivePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        importSelection(it, isArchive = true)
    }

    private fun importSelection(uri: Uri?, isArchive: Boolean) {
        if (uri == null) return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            reader.importSource(uri, isArchive)
        } catch (_: SecurityException) {
            reader.showError("无法保留读取权限，请通过系统选择器重新选择漫画。")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val isPicoHeadset = Build.MANUFACTURER.startsWith("pico", ignoreCase = true) ||
            Build.BRAND.equals("pico", ignoreCase = true)
        if (isPicoHeadset) {
            // PICO 的二维应用默认使用横窗，竖窗能为整页漫画提供更大的显示面积。
            //noinspection SourceLockedOrientationActivity
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.BLACK),
        )
        setContent {
            val covers = remember { coverImageLoader(applicationContext, reader.images) }
            val superResolution = remember { ReaderSuperResolution(applicationContext) }
            val appearance by display.appearance.collectAsStateWithLifecycle(initialValue = ReaderAppearance())
            val playbackSpeed by display.playbackSpeed.collectAsStateWithLifecycle(initialValue = ReaderPlaybackSpeed.Normal)
            var sourceDialog by rememberSaveable { mutableStateOf<String?>(null) }
            var clearCacheDialog by rememberSaveable { mutableStateOf(false) }
            var bookToDeleteId by rememberSaveable { mutableStateOf<String?>(null) }
            var bookActionsId by rememberSaveable { mutableStateOf<String?>(null) }
            var bookToOrganizeId by rememberSaveable { mutableStateOf<String?>(null) }
            val libraryState = rememberSaveableStateHolder()
            val bookState = rememberSaveableStateHolder()
            DisposableEffect(covers) { onDispose { covers.shutdown() } }
            MaterialTheme(colorScheme = ReaderColors) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                        val selected = reader.selectedBook
                        val chapter = reader.activeChapter
                        val browser = reader.webDavBrowser
                        when {
                            reader.loading -> {
                                BackHandler { reader.cancelLoading() }
                                val onCancel = if (reader.canCancelLoading) reader::cancelLoading else null
                                OperationScreen(reader.operation, onCancel)
                            }
                            chapter != null && selected != null -> key(reader.sessionId) {
                                ReaderSystemBars(window)
                                val session = reader.sessionId
                                var showChapters by rememberSaveable { mutableStateOf(false) }
                                ReaderScreen(
                                    chapter = chapter,
                                    chapters = reader.readingChapters,
                                    readingMode = if (!selected.isWebDav) null
                                        else if (reader.readingOffline) "离线阅读" else "在线阅读",
                                    window = window,
                                    fitFullPageWhenImmersive = isPicoHeadset,
                                    readerInFront = !showChapters && reader.error == null,
                                    images = reader.images,
                                    thumbnails = covers,
                                    indexedAt = selected.indexedAt,
                                    initialAnchor = reader.currentAnchor,
                                    onAnchor = { anchor, visible -> reader.reportAnchor(session, anchor, visible) },
                                    onSaveAnchor = reader::flushAnchor,
                                    onChapterList = { showChapters = true },
                                    previousEdge = reader.previousChapterEdge,
                                    nextEdge = reader.nextChapterEdge,
                                    onLoadEdge = { id, retry -> reader.loadReaderEdge(session, id, retry) },
                                    onReloadChapter = reader::reopenChapter,
                                    onSaveOffline = { chapterId ->
                                        reader.closeReader()
                                        reader.requestOfflineManager(chapterId)
                                    },
                                    onClose = reader::closeReader,
                                    appearance = appearance,
                                    appearanceError = display.error,
                                    onUpdateAppearance = display::update,
                                    playbackSpeed = playbackSpeed,
                                    onPlaybackSpeed = display::setPlaybackSpeed,
                                    superResolution = superResolution,
                                )
                                if (showChapters) {
                                    ChapterSheet(
                                        selected, chapter.id, reader.chapterPosition, reader,
                                        onDismiss = { showChapters = false },
                                        onSelect = {
                                            showChapters = false
                                            if (it.id != chapter.id) reader.openChapter(it.id)
                                        },
                                        offlineOnly = selected.isWebDav && reader.readingOffline,
                                    )
                                }
                            }
                            selected != null -> bookState.SaveableStateProvider(selected.id) {
                                val closeBook = {
                                    bookState.removeState(selected.id)
                                    reader.closeBook()
                                }
                                BackHandler(onBack = closeBook)
                                BookScreen(
                                    selected, covers, reader, closeBook,
                                    onOrganize = { bookToOrganizeId = selected.id },
                                    onDelete = { bookToDeleteId = selected.id },
                                )
                            }
                            browser != null -> libraryState.SaveableStateProvider("webDav") {
                                val closeWebDav = {
                                    libraryState.removeState("webDav")
                                    reader.closeWebDav()
                                }
                                BackHandler { if (browser.canGoBack) reader.webDavBack() else closeWebDav() }
                                WebDavScreen(browser, covers, reader::webDavBack, closeWebDav,
                                    reader::browseWebDav, reader::importWebDav, reader::retryWebDav)
                            }
                            else -> libraryState.SaveableStateProvider("library") {
                                LibraryScreen(
                                    reader, covers,
                                    onDirectory = { directoryPicker.launch(null) },
                                    onWebDav = { sourceDialog = "dav" },
                                    onHttps = { sourceDialog = "link" },
                                    onClearCache = { clearCacheDialog = true },
                                    // 部分文件提供方将 CBZ 标为通用二进制，由导入器验证 ZIP 格式。
                                    onArchive = { archivePicker.launch(arrayOf("*/*")) },
                                    onBookActions = { bookActionsId = it },
                                )
                            }
                        }
                        fun findBook(id: String): BookSummary? =
                            reader.books.firstOrNull { it.id == id } ?: selected?.takeIf { it.id == id }

                        bookActionsId?.let(::findBook)?.let { book ->
                            BookActionsDialog(
                                book, reader.editingLibrary, onDismiss = { bookActionsId = null },
                                onFavorite = {
                                    bookActionsId = null
                                    reader.setFavorite(book)
                                },
                                onOrganize = {
                                    bookActionsId = null
                                    bookToOrganizeId = book.id
                                },
                                onDelete = {
                                    bookActionsId = null
                                    bookToDeleteId = book.id
                                },
                            )
                        }
                        val shelves = reader.bookshelves
                        val bookToOrganize = bookToOrganizeId?.let(::findBook)
                        if (bookToOrganize != null && shelves != null) {
                            BookShelvesDialog(
                                bookToOrganize, shelves, reader.editingLibrary, onDismiss = { bookToOrganizeId = null },
                            ) { shelfIds, name ->
                                reader.organizeBook(bookToOrganize.id, shelfIds, name) { bookToOrganizeId = null }
                            }
                        }
                        bookToDeleteId?.let(::findBook)?.let { book ->
                            DeleteBookDialog(
                                book,
                                onDismiss = { bookToDeleteId = null },
                                onDelete = {
                                    bookToDeleteId = null
                                    reader.deleteBook(book.id)
                                },
                            )
                        }
                        sourceDialog?.let { kind ->
                            val savedConnections = if (kind == "dav") {
                                val connections by produceState<List<SavedWebDavConnection>?>(null) {
                                    value = reader.savedWebDavConnections()
                                }
                                connections
                            } else emptyList()
                            if (savedConnections == null || savedConnections.isNotEmpty()) {
                                SavedWebDavConnectionsDialog(
                                    savedConnections,
                                    onDismiss = { sourceDialog = null },
                                    onManualConnect = { sourceDialog = "dav-manual" },
                                    onReconnect = { location ->
                                        sourceDialog = null
                                        reader.reconnectWebDav(location)
                                    },
                                )
                            } else {
                                RemoteSourceDialog(kind != "link", onDismiss = { sourceDialog = null },
                                    onConnect = { url, path, user, password ->
                                        sourceDialog = null
                                        reader.connectWebDav(url, path, user, password)
                                    }, onLink = {
                                        sourceDialog = null
                                        reader.importHttpsArchive(it)
                                    })
                            }
                        }
                        if (clearCacheDialog) AlertDialog(
                            onDismissRequest = { clearCacheDialog = false }, title = { Text("清理阅读缓存") },
                            text = { Text("清理临时下载的漫画文件。已保存的离线章节和阅读进度会保留。") },
                            confirmButton = { TextButton(onClick = {
                                clearCacheDialog = false
                                covers.memoryCache?.clear()
                                reader.clearOrdinaryCache()
                            }) { Text("清理") } },
                            dismissButton = { TextButton(onClick = { clearCacheDialog = false }) { Text("取消") } },
                        )
                        reader.error?.let { message ->
                            AlertDialog(
                                onDismissRequest = { reader.showError(null) },
                                title = { Text("操作提示") }, text = { Text(message) },
                                confirmButton = {
                                    if (reader.offlineChapterRequired != null) {
                                        TextButton(reader::openOfflineManager) { Text("保存离线") }
                                    } else if (reader.canRetry) TextButton(reader::retryOperation) { Text("重试") }
                                    else TextButton({ reader.showError(null) }) { Text("知道了") }
                                },
                                dismissButton = {
                                    if (reader.canRetry || reader.offlineChapterRequired != null) {
                                        TextButton({ reader.showError(null) }) { Text("关闭") }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        reader.flushAnchor()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReaderSystemBars(window: Window) {
    val controller = remember(window) { WindowCompat.getInsetsController(window, window.decorView) }
    val systemBars = WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars()
    DisposableEffect(controller) {
        val originalBehavior = controller.systemBarsBehavior
        // 从边缘唤出的系统栏需要参与 safeDrawing，避免盖住漫画。
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        controller.hide(systemBars)
        onDispose {
            controller.systemBarsBehavior = originalBehavior
            controller.show(systemBars)
        }
    }
    val hasFocus = LocalWindowInfo.current.isWindowFocused
    val barsVisible = WindowInsets.areStatusBarsVisible || WindowInsets.areNavigationBarsVisible
    LaunchedEffect(controller, hasFocus, barsVisible) {
        if (hasFocus && barsVisible) {
            delay(SYSTEM_BARS_HIDE_DELAY_MS)
            controller.hide(systemBars)
        }
    }
}

@Composable
private fun DeleteBookDialog(book: BookSummary, onDismiss: () -> Unit, onDelete: () -> Unit) {
    val removedData = if (book.isRemote) "阅读进度、收藏、书架分类和此书独有的离线副本" else "阅读进度、收藏和书架分类"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("删除图书") },
        text = { Text("“${book.name}”将从图书库移除，同时清除${removedData}。") },
        confirmButton = {
            TextButton(onClick = onDelete) { Text("删除", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private val ReaderColors = lightColorScheme(
    primary = Color(0xFF285B8A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E8FA),
    onPrimaryContainer = Color(0xFF173B5E),
    secondary = Color(0xFF4D6174),
    surface = Color.White,
    background = Color.White,
    onBackground = Color(0xFF17222D),
    onSurface = Color(0xFF17222D),
    surfaceVariant = Color(0xFFE7EDF4),
    onSurfaceVariant = Color(0xFF425363),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF4F7FA),
    surfaceContainer = Color(0xFFEBF0F6),
    surfaceContainerHigh = Color(0xFFE5ECF4),
    surfaceContainerHighest = Color(0xFFDFE7F0),
    outline = Color(0xFF697A8A),
    outlineVariant = Color(0xFFDCE5EE),
)
