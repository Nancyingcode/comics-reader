package io.github.kai.reader

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class LibraryOperation(val label: String, val progress: RemoteDownloadProgress? = null)

internal data class WebDavBrowser(
    val path: String,
    val server: String? = null,
    val entries: List<RemoteDavEntry> = emptyList(),
    val canGoBack: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
)

class ReaderViewModel(application: Application) : AndroidViewModel(application) {
    private val library = LibraryRepository.get(application)
    val images = library.images

    private var navigationJob: Job? = null
    private var navigationAttempt: NavigationAttempt? = null
    private var retryRequest by mutableStateOf<NavigationRequest?>(null)
    private var webDavJob: Job? = null
    private var webDavTrail = emptyList<RemoteLocation>()
    private var retryWebDavRequest: (() -> Unit)? = null
    private var saveJob: Job? = null
    private var pendingAnchor: ReadingAnchor? = null
    private var nextSessionId = 0L
    private var session by mutableStateOf<ReaderSession?>(null)
    private var waitingForBooks by mutableStateOf(true)
    private var migratingHistory by mutableStateOf(true)

    val activeChapter: LocalChapter? get() = session?.opened?.chapter
    internal val readingOffline: Boolean get() = session?.opened?.isOffline == true
    internal val chapterPosition: Int get() = session?.opened?.chapterPosition ?: 0
    internal val nextChapterId: String? get() = session?.opened?.nextChapterId
    val sessionId: Long get() = session?.id ?: 0L
    val libraryLoading: Boolean get() = waitingForBooks || migratingHistory
    val loading: Boolean get() = operation != null
    internal val canRetry: Boolean get() = retryRequest != null
    internal val canCancelLoading: Boolean get() = navigationAttempt?.request?.canCancel != false
    var currentAnchor: ReadingAnchor? = null
        private set
    var books by mutableStateOf<List<BookSummary>>(emptyList())
        private set
    internal var bookshelves by mutableStateOf<List<Bookshelf>?>(null)
        private set
    internal var editingLibrary by mutableStateOf(false)
        private set
    var selectedBook by mutableStateOf<BookSummary?>(null)
        private set
    internal var operation by mutableStateOf<LibraryOperation?>(null)
        private set
    internal var webDavBrowser by mutableStateOf<WebDavBrowser?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    internal var offlineChapterRequired by mutableStateOf<String?>(null)
        private set
    internal var offlineRequest by mutableStateOf<String?>(null)
        private set
    internal var offlineRevision by mutableIntStateOf(0)
        private set

    init {
        viewModelScope.launch {
            try {
                library.books.collect { summaries ->
                    books = summaries
                    waitingForBooks = false
                    val selection = selectedBook ?: return@collect
                    selectedBook = summaries.firstOrNull { it.id == selection.id } ?: selection
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logLibraryError(failure)
                showError("无法读取本地书库。")
            } finally {
                waitingForBooks = false
            }
        }
        viewModelScope.launch {
            try {
                library.bookshelves.collect { bookshelves = it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logLibraryError(failure)
                bookshelves = emptyList()
                showError("无法读取我的书架。")
            }
        }
        viewModelScope.launch {
            try {
                val unavailable = library.restoreLegacyLibrary()
                if (unavailable > 0 && error == null) {
                    showError("有 $unavailable 个旧版目录暂时无法访问。重新选择来源后会恢复仍然存在的页面记录。")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logLibraryError(failure)
                if (error == null) showError("暂时无法导入旧版阅读记录。")
            } finally {
                migratingHistory = false
            }
        }
    }

    fun importSource(source: Uri, isArchive: Boolean) {
        navigate { library.importSource(source, isArchive) }
    }

    internal suspend fun savedWebDavConnections(): List<SavedWebDavConnection> = library.remote.savedWebDavConnections()

    internal fun connectWebDav(server: String, rootPath: String, username: String, password: String) {
        openWebDav(rootPath.ifBlank { "/" }) {
            library.remote.connectWebDav(server, rootPath, username, password)
        }
    }

    internal fun reconnectWebDav(location: RemoteLocation) {
        openWebDav(location.displayPath) { WebDavDirectory(location, library.remote.listWebDav(location)) }
    }

    private fun openWebDav(path: String, readRoot: suspend () -> WebDavDirectory) {
        webDavTrail = emptyList()
        loadWebDav(WebDavBrowser(path), emptyList(), readRoot)
    }

    internal fun browseWebDav(entry: RemoteDavEntry) {
        val browser = webDavBrowser ?: return
        if (!entry.isDirectory || browser.loading) return
        browseWebDavDirectory(browser, webDavTrail, entry.location)
    }

    internal fun webDavBack() {
        val browser = webDavBrowser ?: return
        if (!browser.canGoBack || browser.loading) return
        val parentTrail = webDavTrail.dropLast(1)
        browseWebDavDirectory(browser, parentTrail.dropLast(1), parentTrail.last())
    }

    private fun browseWebDavDirectory(browser: WebDavBrowser, ancestors: List<RemoteLocation>, folder: RemoteLocation) {
        loadWebDav(browser, ancestors) { WebDavDirectory(folder, library.remote.listWebDav(folder)) }
    }

    private fun loadWebDav(
        previous: WebDavBrowser,
        ancestors: List<RemoteLocation>,
        readDirectory: suspend () -> WebDavDirectory,
    ) {
        webDavJob?.cancel()
        retryWebDavRequest = null
        webDavBrowser = previous.copy(loading = true, error = null)
        webDavJob = viewModelScope.launch {
            try {
                val (folder, entries) = readDirectory()
                ensureActive()
                webDavTrail = ancestors + folder
                webDavBrowser = WebDavBrowser(folder.displayPath, folder.url.host, entries, canGoBack = ancestors.isNotEmpty())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                val failed = previous.copy(loading = false, error = libraryErrorMessage(failure))
                retryWebDavRequest = { loadWebDav(failed, ancestors, readDirectory) }
                webDavBrowser = failed
            }
        }
    }

    internal fun closeWebDav() {
        webDavJob?.cancel()
        webDavJob = null
        webDavTrail = emptyList()
        retryWebDavRequest = null
        webDavBrowser = null
    }

    internal fun importWebDav(entry: RemoteDavEntry? = null) {
        val browser = webDavBrowser ?: return
        val canImport = !loading && !browser.loading && browser.error == null
        if (!canImport) return
        val folder = webDavTrail.lastOrNull() ?: return
        navigate("正在导入 WebDAV 漫画…", retriable = true) { progress ->
            val bookId = if (entry == null) {
                library.importWebDavFolder(folder, progress)
            } else {
                library.importWebDav(entry, progress)
            }
            selectedBook = requireBook(bookId)
        }
    }

    internal fun importHttpsArchive(url: String) {
        navigate("正在导入远程压缩包…", retriable = true) { progress ->
            val bookId = library.importHttpsArchive(url, progress)
            selectedBook = requireBook(bookId)
        }
    }

    fun selectBook(bookId: String) {
        navigate { selectedBook = requireBook(bookId) }
    }

    internal fun setFavorite(book: BookSummary) = editLibrary {
        library.setFavorite(book.id, isFavorite = !book.isFavorite)
    }

    internal fun createBookshelf(name: String, onSaved: () -> Unit) = editLibrary(onSaved) {
        library.createBookshelf(name)
    }

    internal fun renameBookshelf(shelfId: Long, name: String, onSaved: () -> Unit) = editLibrary(onSaved) {
        library.renameBookshelf(shelfId, name)
    }

    internal fun deleteBookshelf(shelfId: Long, onSaved: () -> Unit) = editLibrary(onSaved) {
        library.deleteBookshelf(shelfId)
    }

    internal fun organizeBook(bookId: String, shelfIds: List<Long>, newShelfName: String?, onSaved: () -> Unit) =
        editLibrary(onSaved) { library.organizeBook(bookId, shelfIds, newShelfName) }

    private fun editLibrary(onSaved: () -> Unit = {}, action: suspend () -> Unit) {
        if (editingLibrary) return
        editingLibrary = true
        viewModelScope.launch {
            try {
                action()
                onSaved()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logLibraryError(failure)
                retryRequest = null
                showError((failure as? IOException)?.message ?: "无法保存书架变更，请重试。")
            } finally {
                editingLibrary = false
            }
        }
    }

    internal fun deleteBook(bookId: String) {
        navigate("正在删除图书…", retriable = true, canCancel = false) {
            library.deleteBook(bookId)
            if (selectedBook?.id == bookId) selectedBook = null
        }
    }

    internal fun refreshBook(bookId: String) {
        navigate("正在刷新远程漫画…", retriable = true) { progress ->
            library.refreshBook(bookId, progress)
            reloadSelectedBook(bookId)
        }
    }

    internal fun saveOffline(chapterId: String) {
        saveOffline(listOf(chapterId))
    }

    internal fun saveOffline(chapterIds: List<String>) {
        val bookId = selectedBook?.id ?: return
        navigate("正在保存离线章节…", retriable = true) { progress ->
            try {
                chapterIds.forEachIndexed { index, chapterId ->
                    library.saveOffline(bookId, chapterId) { value ->
                        if (chapterIds.size == 1) progress(value)
                        else {
                            val fraction = value.totalBytes?.takeIf { it > 0 }
                                ?.let { (value.downloadedBytes.toDouble() / it).coerceIn(0.0, 1.0) } ?: 0.0
                            progress(RemoteDownloadProgress(
                                (index * 100L) + (fraction * 100).toLong(), chapterIds.size * 100L,
                                isByteProgress = false,
                            ))
                        }
                    }
                }
            } finally {
                offlineRevision++
                if (currentCoroutineContext().isActive) reloadSelectedBook(bookId)
            }
        }
    }

    internal fun removeOffline(chapterId: String) {
        val bookId = selectedBook?.id ?: return
        navigate("正在删除离线章节…", retriable = true) {
            try {
                library.removeOffline(bookId, chapterId)
            } finally {
                // 离线文件的变化不会触发 Room 书库更新，界面需要重新读取占用。
                offlineRevision++
            }
            reloadSelectedBook(bookId)
        }
    }

    internal fun clearOrdinaryCache() {
        navigate("正在清理普通缓存…", retriable = true) {
            library.clearOrdinaryCache()
        }
    }

    internal suspend fun previewChapter(book: BookSummary, chapterId: String?) =
        library.chapterPreview(book, chapterId)

    internal suspend fun previewChapters(book: BookSummary, start: Int, end: Int) =
        library.chapterWindow(book, start, end)

    internal suspend fun offlineChapters(book: BookSummary) = library.offlineChapters(book)

    internal fun openOfflineManager() {
        offlineChapterRequired?.let(::requestOfflineManager)
        showError(null)
    }

    internal fun requestOfflineManager(chapterId: String) {
        offlineRequest = chapterId
    }

    internal fun consumeOfflineRequest() {
        offlineRequest = null
    }

    internal suspend fun previewPages(bookId: String, chapterId: String, start: Int, end: Int) =
        library.pageWindow(bookId, chapterId, start, end)

    internal suspend fun previewPagePosition(bookId: String, chapterId: String, pageKey: String) =
        library.pagePosition(bookId, chapterId, pageKey)

    internal fun loadChapterPreview(bookId: String, chapterId: String) {
        navigate("正在加载本章预览…", retriable = true) { progress ->
            library.prepareChapterPreview(bookId, chapterId, progress)
            reloadSelectedBook(bookId)
        }
    }

    private suspend fun requireBook(bookId: String): BookSummary =
        library.bookSummary(bookId) ?: throw IOException("这部漫画已不在书架中。")

    private suspend fun reloadSelectedBook(bookId: String) {
        if (selectedBook?.id != bookId) return
        val book = requireBook(bookId)
        if (selectedBook?.id == bookId) selectedBook = book
    }

    fun openChapter(chapterId: String, fromStart: Boolean = false) {
        val bookId = selectedBook?.id ?: return
        val mode = if (selectedBook?.isWebDav == true && readingOffline) RemoteReadMode.Offline else RemoteReadMode.Default
        openReading(bookId, chapterId, if (fromStart) ChapterStart.Beginning else ChapterStart.Resume, mode)
    }

    internal fun readOffline(chapterId: String) {
        val bookId = selectedBook?.id ?: return
        openReading(bookId, chapterId, ChapterStart.Resume, RemoteReadMode.Offline)
    }

    internal fun openPage(bookId: String, chapterId: String, pageKey: String) {
        if (selectedBook?.id != bookId) return
        openReading(bookId, chapterId, ChapterStart.AtPage(pageKey))
    }

    fun resumeBook(bookId: String) {
        openReading(bookId, chapterId = null, ChapterStart.Resume)
    }

    internal fun startBook(bookId: String) {
        openReading(bookId, chapterId = null, ChapterStart.Beginning)
    }

    internal fun reopenChapter(chapterId: String) {
        val bookId = selectedBook?.id ?: return
        val mode = if (selectedBook?.isWebDav == true && readingOffline) RemoteReadMode.Offline else RemoteReadMode.Online
        openReading(bookId, chapterId, ChapterStart.Resume, mode)
    }

    private fun openReading(bookId: String, chapterId: String?, start: ChapterStart, mode: RemoteReadMode = RemoteReadMode.Default) {
        val book = selectedBook?.takeIf { it.id == bookId } ?: books.firstOrNull { it.id == bookId }
        val isRemote = book?.isRemote == true
        navigate(label = "正在打开章节…", retriable = isRemote) { progress ->
            val opened = try {
                library.openChapter(bookId, chapterId, start, mode, progress)
            } catch (failure: OfflineChapterRequired) {
                selectedBook = book ?: requireBook(bookId)
                throw failure
            }
            try {
                currentCoroutineContext().ensureActive()
            } catch (cancelled: CancellationException) {
                opened.close()
                throw cancelled
            }
            selectedBook = opened.book
            currentAnchor = opened.anchor
            session = ReaderSession(++nextSessionId, opened)
            library.recordOpened(opened)
        }
    }

    private fun navigate(
        label: String = "正在读取漫画…",
        retriable: Boolean = false,
        canCancel: Boolean = true,
        action: suspend ((RemoteDownloadProgress) -> Unit) -> Unit,
    ) {
        runNavigation(NavigationRequest(label, retriable, canCancel, action))
    }

    private fun runNavigation(request: NavigationRequest) {
        navigationJob?.cancel()
        finishReading()
        val attempt = NavigationAttempt(request)
        navigationAttempt = attempt
        retryRequest = null
        operation = LibraryOperation(request.label)
        offlineChapterRequired = null
        error = null
        navigationJob = viewModelScope.launch {
            val progress = MutableStateFlow<RemoteDownloadProgress?>(null)
            val observer = launch {
                progress.collect { value ->
                    if (navigationAttempt === attempt) operation = LibraryOperation(request.label, value)
                }
            }
            try {
                request.action { progress.value = it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                offlineChapterRequired = (failure as? OfflineChapterRequired)?.chapterId
                if (offlineChapterRequired == null) offerRetry(request)
                showError(libraryErrorMessage(failure))
            } finally {
                observer.cancel()
                // A cancelled request may finish after a newer navigation request has started.
                if (navigationAttempt === attempt) {
                    navigationAttempt = null
                    operation = null
                }
            }
        }
    }

    private fun offerRetry(request: NavigationRequest) {
        if (!request.retriable) return
        retryRequest = request
    }

    internal fun retryWebDav() {
        retryWebDavRequest?.invoke()
    }

    internal fun retryOperation() {
        retryRequest?.let(::runNavigation)
    }

    fun reportAnchor(sessionId: Long, anchor: ReadingAnchor) {
        if (session?.id != sessionId || currentAnchor == anchor) return
        currentAnchor = anchor
        pendingAnchor = anchor
        if (saveJob?.isActive == true) return
        saveJob = viewModelScope.launch {
            delay(350)
            flushAnchor()
        }
    }

    fun flushAnchor() {
        saveJob?.cancel()
        saveJob = null
        val opened = session?.opened ?: return
        val anchor = pendingAnchor ?: return
        pendingAnchor = null
        library.saveAnchor(opened, anchor)
    }

    fun closeReader() {
        cancelLoading()
        finishReading()
    }

    fun closeBook() {
        closeReader()
        selectedBook = null
    }

    fun cancelLoading() {
        val active = navigationAttempt
        if (!canCancelLoading) return
        navigationAttempt = null
        navigationJob?.cancel()
        navigationJob = null
        operation = null
        if (active?.request?.retriable == true) {
            offerRetry(active.request)
            showError("操作已取消。")
        }
    }

    fun showError(message: String?) {
        if (message == null) offlineChapterRequired = null
        error = message
    }

    override fun onCleared() {
        finishReading()
        super.onCleared()
    }

    private fun finishReading() {
        flushAnchor()
        val previous = session
        session = null
        currentAnchor = null
        previous?.opened?.close()
    }

    private fun libraryErrorMessage(failure: Exception): String = when (failure) {
        is SecurityException -> "文件访问权限已失效，请重新选择这个来源。"
        is IOException -> failure.message ?: "无法读取这个来源，请检查文件是否仍可访问。"
        is IllegalArgumentException -> "来源地址或文件无效，请检查后重试。"
        else -> {
            logLibraryError(failure)
            "暂时无法打开这部漫画。"
        }
    }

    private fun logLibraryError(failure: Exception) {
        Log.e("KaiLibrary", "Unable to access the library", failure)
    }

    private data class NavigationRequest(
        val label: String,
        val retriable: Boolean,
        val canCancel: Boolean,
        val action: suspend ((RemoteDownloadProgress) -> Unit) -> Unit,
    )

    private class NavigationAttempt(val request: NavigationRequest)

    private data class ReaderSession(val id: Long, val opened: OpenedChapter)
}
