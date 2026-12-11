package io.github.kai.reader

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import androidx.room.Room
import androidx.room.withTransaction
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class OpenedChapter(
    val book: BookSummary,
    val chapter: LocalChapter,
    val chapterPosition: Int,
    val previousChapterId: String?,
    val nextChapterId: String?,
    val anchor: ReadingAnchor,
    val start: ChapterStart,
    pages: List<LibraryPage>,
    private val remote: RemoteOpenedChapter?,
) {
    private val pagesById = pages.associateBy { it.image.id }
    val isOffline: Boolean get() = remote?.isOffline == true

    fun page(pageId: String): LibraryPage? = pagesById[pageId]

    fun close() = remote?.close()
}

internal sealed interface ChapterStart {
    data object Resume : ChapterStart
    data object Beginning : ChapterStart
    data object End : ChapterStart
    data class AtPage(val sourceKey: String) : ChapterStart
}

internal class OfflineChapterRequired(val chapterId: String, cause: RemoteOfflineRequired) : IOException(cause.message, cause)

internal data class OfflineChapter(val chapter: ChapterSummary, val savedBytes: Long?, val estimatedBytes: Long?)

internal class LibraryRepository private constructor(context: Context) {
    val images = LocalImages(context)
    val remote = images.remote
    private val database = Room.databaseBuilder(context, LibraryDatabase::class.java, "local-library.db")
        .addMigrations(LIBRARY_MIGRATION_1_2, LIBRARY_MIGRATION_2_3)
        .build()
    private val dao = database.library()
    private val legacyPreferences = context.getSharedPreferences("local-reading", Context.MODE_PRIVATE)
    private val legacy by lazy { LegacyReading(legacyPreferences.all) }

    private val writes = Mutex()
    // 删除图书期间不能再发布该书的离线副本，下载本身仍允许其他数据库写入。
    private val offlineChanges = Mutex()
    private val writeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val books = dao.observeBooks().map { rows -> rows.map(BookSummaryRow::summary) }
    val bookshelves = dao.observeBookshelves()

    suspend fun setFavorite(bookId: String, isFavorite: Boolean) = writes.withLock {
        dao.setFavorite(bookId, isFavorite)
    }

    suspend fun createBookshelf(name: String) {
        writes.withLock { insertBookshelf(name) }
    }

    suspend fun renameBookshelf(shelfId: Long, name: String) = writes.withLock {
        if (dao.renameBookshelf(shelfId, bookshelfName(name)) == 0) {
            val message = if (shelfId in dao.bookshelfIds()) "这个书架名称已存在。" else "这个书架已被删除。"
            throw IOException(message)
        }
    }

    suspend fun deleteBookshelf(shelfId: Long) = writes.withLock {
        dao.deleteBookshelf(shelfId)
    }

    suspend fun organizeBook(bookId: String, shelfIds: Collection<Long>, newShelfName: String?) = writes.withLock {
        // 创建书架和更新分类必须同时成功，重名时需要保留原来的归类。
        database.withTransaction {
            if (dao.book(bookId) == null) throw IOException("这部漫画已不在书库中。")
            val selectedIds = shelfIds.intersect(dao.bookshelfIds().toSet()).toMutableSet()
            newShelfName?.let { selectedIds.add(insertBookshelf(it)) }
            dao.clearBookShelves(bookId)
            dao.putShelfBooks(selectedIds.map { LibraryShelfBook(it, bookId) })
        }
    }

    private suspend fun insertBookshelf(name: String): Long {
        val id = dao.insertBookshelf(LibraryShelf(name = bookshelfName(name)))
        if (id == -1L) throw IOException("这个书架名称已存在。")
        return id
    }

    private fun bookshelfName(name: String): String =
        name.trim().ifEmpty { throw IOException("请输入书架名称。") }

    suspend fun importSource(source: Uri, isArchive: Boolean) = withContext(Dispatchers.IO) {
        val indexed = images.index(source, isArchive)
        saveIndex(indexed)
    }

    suspend fun importWebDav(entry: RemoteDavEntry, onProgress: (RemoteDownloadProgress) -> Unit): String =
        saveIndex(remote.indexWebDav(entry, onProgress))

    suspend fun importWebDavFolder(folder: RemoteLocation, onProgress: (RemoteDownloadProgress) -> Unit): String =
        saveIndex(remote.indexWebDavFolder(folder, onProgress))

    suspend fun importHttpsArchive(url: String, onProgress: (RemoteDownloadProgress) -> Unit): String =
        saveIndex(remote.importDirect(url, onProgress))

    suspend fun refreshBook(bookId: String, onProgress: (RemoteDownloadProgress) -> Unit) {
        val previous = dao.book(bookId) ?: throw IOException("这部漫画已不在书架中。")
        val index = remote.refreshIndex(previous.sourceUri, previous.isArchive, onProgress)
        saveIndex(index, expectedIndexedAt = previous.indexedAt)
    }

    suspend fun deleteBook(bookId: String) = offlineChanges.withLock {
        writes.withLock {
            // 书架记录和离线副本分开存储，确认删除后应一并清理，即使界面已退出。
            withContext(Dispatchers.IO + NonCancellable) {
                val book = dao.book(bookId) ?: return@withContext
                if (RemoteLocation.fromId(book.sourceUri) != null) {
                    for (chapterId in dao.unsharedChapterIds(bookId)) remote.deleteOffline(chapterId)
                }
                val isLegacyTree = !book.isArchive && legacy.trees.any { documentKey(it) == book.sourceKey }
                if (isLegacyTree) {
                    val saved = legacyPreferences.edit().putBoolean(legacyRemovalKey(book.sourceKey), true).commit()
                    if (!saved) throw IOException("无法保存书架变更，请重试。")
                }
                dao.deleteBook(bookId)
            }
        }
    }

    suspend fun restoreLegacyLibrary(): Int = withContext(Dispatchers.IO) {
        var unavailable = 0
        for (tree in legacy.trees) {
            val sourceKey = documentKey(tree)
            if (wasLegacyBookRemoved(sourceKey)) continue
            if (dao.bookForSource(sourceKey, isArchive = false) != null) continue
            val indexed = try {
                images.index(tree.toUri(), isArchive = false)
            } catch (failure: IOException) {
                unavailable++
                continue
            } catch (failure: SecurityException) {
                unavailable++
                continue
            } catch (failure: IllegalArgumentException) {
                unavailable++
                continue
            }
            // Keep the old preferences so an unavailable directory can recover on a later import.
            writes.withLock {
                database.withTransaction {
                    if (wasLegacyBookRemoved(sourceKey)) return@withTransaction
                    if (dao.bookForSource(sourceKey, isArchive = false) != null) return@withTransaction
                    replaceIndex(indexed, sourceKey, previous = null)
                }
            }
        }
        unavailable
    }

    private fun wasLegacyBookRemoved(sourceKey: String): Boolean =
        legacyPreferences.getBoolean(legacyRemovalKey(sourceKey), false)

    suspend fun bookSummary(bookId: String): BookSummary? = dao.bookSummary(bookId)?.summary()

    suspend fun chapterWindow(book: BookSummary, start: Int, end: Int): List<ChapterSummary> =
        dao.chapterWindow(book.id, start, end).map { it.summary(book.isRemote) }

    suspend fun offlineChapters(book: BookSummary): List<OfflineChapter> {
        val rows = dao.chapterWindow(book.id, 0, book.chapterCount)
        val sizes = remote.offlineSizes(rows.map(ChapterSummaryRow::id))
        return rows.map { row ->
            val saved = sizes[row.id]
            val archive = ArchiveLocation.fromChapterId(row.id)
            val estimate = when {
                saved != null -> null
                archive?.path == "" -> RemoteVersion.decode(row.sourceVersion)?.length?.takeIf { it > 0 }
                row.pageCount == 0 -> null
                else -> remote.estimateOfflinePages(
                    LocalChapter(row.id, row.name, dao.pages(book.id, row.id).map { it.image.readerPage() }, row.sourceVersion),
                )
            }
            OfflineChapter(row.summary(isRemote = true, isOffline = saved != null), saved, estimate)
        }
    }

    suspend fun previewChapterSummaries(book: BookSummary): List<ChapterSummary> =
        dao.chapterWindow(book.id, 0, book.chapterCount).map { it.summary(book.isRemote, isOffline = false) }

    suspend fun canPreviewChapter(book: BookSummary, chapter: ChapterSummary): Boolean {
        val needsImageListing = !chapter.isIndexed && ArchiveLocation.fromChapterId(chapter.id) == null
        if (needsImageListing) {
            // 散图只需读取目录元数据，可直接补齐旧索引和按需加载的章节。
            prepareChapterPreview(book.id, chapter.id) {}
            return true
        }
        return remote.canPreviewChapter(chapter.id, chapter.sourceVersion)
    }

    private suspend fun ChapterSummaryRow.summary(isRemote: Boolean): ChapterSummary =
        summary(isRemote, isOffline = isRemote && remote.hasOfflineSnapshot(id))

    suspend fun pageWindow(bookId: String, chapterId: String, start: Int, end: Int): List<LibraryPage> =
        dao.pageWindow(bookId, chapterId, start, end)

    suspend fun pagePosition(bookId: String, chapterId: String, pageKey: String): Int? =
        dao.pagePosition(bookId, chapterId, pageKey)

    private suspend fun chapterIndex(bookId: String, chapterId: String?, startAtFirst: Boolean = false): ChapterIndex = writes.withLock {
        database.withTransaction {
            val book = dao.book(bookId) ?: throw IOException("这部漫画已不在书架中。")
            val isRemote = RemoteLocation.fromId(book.sourceUri) != null
            val chapter = when {
                chapterId != null -> dao.chapter(bookId, chapterId)
                startAtFirst -> dao.chapterIdAt(bookId, 0)?.let { dao.chapter(bookId, it) }
                else -> dao.chapterToResume(bookId, book.lastChapterKey, canOpenUnindexed = isRemote)
            } ?: throw IOException("找不到可阅读的章节，请重新导入漫画。")
            val progress = dao.chapterProgress(bookId, chapter.sourceKey)
            ChapterIndex(book, chapter, dao.pages(bookId, chapter.id), progress, isRemote)
        }
    }

    suspend fun openChapter(
        bookId: String,
        chapterId: String?,
        start: ChapterStart,
        mode: RemoteReadMode = RemoteReadMode.Default,
        onProgress: (RemoteDownloadProgress) -> Unit = {},
    ): OpenedChapter {
        val indexed = chapterIndex(bookId, chapterId, startAtFirst = start == ChapterStart.Beginning)
        val source = indexed.readerChapter()
        val isWebDav = RemoteLocation.fromId(indexed.book.sourceUri)?.isWebDav == true
        val readMode = if (isWebDav && mode == RemoteReadMode.Default) RemoteReadMode.Online else mode
        val remoteChapter = try {
            if (indexed.isRemote) remote.openChapter(source, onProgress, readMode) else null
        } catch (failure: RemoteOfflineRequired) {
            throw OfflineChapterRequired(source.id, failure)
        }
        try {
            val chapter = remoteChapter?.chapter ?: images.prepare(source)
            val pages = indexedPages(indexed.chapter, chapter.pages)
            val anchor = resolveOpeningAnchor(pages, indexed.progress, start)
            val prepared = if (indexed.isRemote) {
                resolveOpeningPage(chapter, anchor, onProgress)
            } else {
                chapter
            }
            val preparedPages = if (prepared === chapter) pages else indexedPages(indexed.chapter, prepared.pages)
            val (book, previousChapterId, nextChapterId) = writes.withLock {
                database.withTransaction {
                    val currentBook = dao.book(bookId)
                    val currentChapter = dao.chapter(bookId, source.id)
                    if (currentBook?.indexedAt != indexed.book.indexedAt || currentChapter == null) {
                        throw IOException("漫画索引已更新，请重新打开章节。")
                    }
                    val keepOnlineIndex = isWebDav && remoteChapter?.isOffline == true && indexed.chapter.pageCount > 0
                    val canUsePreparedIndex = !keepOnlineIndex && (remoteChapter?.isOffline != true ||
                        canUpdateFromOffline(indexed.chapter.sourceVersion, prepared.sourceVersion))
                    if (canUsePreparedIndex && currentChapter.canUpdateFrom(indexed.chapter, prepared)) {
                        updatePreparedPages(currentBook, currentChapter, preparedPages, prepared.sourceVersion)
                    }
                    Triple(
                        checkNotNull(bookSummary(bookId)),
                        dao.chapterIdAt(bookId, currentChapter.position - 1),
                        dao.chapterIdAt(bookId, currentChapter.position + 1),
                    )
                }
            }
            val offlineOnly = isWebDav && remoteChapter?.isOffline == true
            suspend fun availableNeighbor(chapterId: String?): String? =
                chapterId?.takeIf { !offlineOnly || remote.hasOfflineSnapshot(it) }
            return OpenedChapter(
                book, prepared, indexed.chapter.position,
                availableNeighbor(previousChapterId), availableNeighbor(nextChapterId),
                anchor, start, preparedPages, remoteChapter,
            ).also { currentCoroutineContext().ensureActive() }
        } catch (failure: Throwable) {
            remoteChapter?.close()
            if (failure is RemoteOfflineRequired) throw OfflineChapterRequired(source.id, failure)
            throw failure
        }
    }

    suspend fun prepareChapterPreview(bookId: String, chapterId: String, onProgress: (RemoteDownloadProgress) -> Unit) {
        val (book, chapter) = database.withTransaction {
            val book = dao.book(bookId) ?: throw IOException("这部漫画已不在书架中。")
            val chapter = dao.chapter(bookId, chapterId) ?: throw IOException("找不到这个章节，请重新打开详情。")
            book to chapter
        }
        if (RemoteLocation.fromId(book.sourceUri) == null) return
        val source = LocalChapter(chapter.id, chapter.name, emptyList(), chapter.sourceVersion)
        val openedChapter = try {
            remote.openChapter(source, onProgress, prepareArchivePages = false)
        } catch (failure: RemoteOfflineRequired) {
            throw OfflineChapterRequired(chapterId, failure)
        }
        openedChapter.use { opened ->
            val prepared = opened.chapter
            writes.withLock {
                database.withTransaction {
                    val currentBook = dao.book(bookId)
                    val currentChapter = dao.chapter(bookId, chapterId)
                    if (currentBook?.indexedAt != book.indexedAt || currentChapter == null) {
                        throw IOException("漫画索引已更新，请重新打开详情。")
                    }
                    val canUseIndex = !opened.isOffline || canUpdateFromOffline(currentChapter.sourceVersion, prepared.sourceVersion)
                    val hasSameIndex = currentChapter.sourceVersion == prepared.sourceVersion &&
                        currentChapter.pageCount == prepared.pages.size
                    // 仅补齐整包缓存时，保留阅读器已探测过的精确尺寸。
                    if (canUseIndex && !hasSameIndex && currentChapter.canUpdateFrom(chapter, prepared)) {
                        updatePreparedPages(currentBook, currentChapter, indexedPages(currentChapter, prepared.pages), prepared.sourceVersion)
                    }
                }
            }
        }
    }

    private suspend fun resolveOpeningPage(
        chapter: LocalChapter,
        anchor: ReadingAnchor,
        onProgress: (RemoteDownloadProgress) -> Unit,
    ): LocalChapter {
        val position = chapter.pages.indexOfFirst { it.id == anchor.pageId }
        val page = chapter.pages[position]
        val hasDimensions = page.width > 0 && page.height > 0
        if (hasDimensions) return chapter

        // Restore into the target page's real height before the first layout, including single-image chapters.
        val sized = images.resolveRemotePage(page, onProgress)
        return chapter.copy(pages = chapter.pages.toMutableList().apply { this[position] = sized })
    }

    suspend fun saveOffline(bookId: String, chapterId: String, onProgress: (RemoteDownloadProgress) -> Unit) =
        offlineChanges.withLock {
            val indexed = chapterIndex(bookId, chapterId)
            if (!indexed.isRemote) return@withLock
            if (RemoteLocation.fromId(indexed.book.sourceUri)?.isWebDav == true && remote.hasOffline(chapterId)) return@withLock
            val saved = remote.saveOffline(indexed.readerChapter(), onProgress)
            val pages = indexedPages(indexed.chapter, saved.pages)
            writes.withLock {
                database.withTransaction {
                    val currentBook = dao.book(bookId) ?: return@withTransaction
                    val currentChapter = dao.chapter(bookId, chapterId) ?: return@withTransaction
                    if (currentBook.indexedAt != indexed.book.indexedAt) return@withTransaction
                    if (!currentChapter.canUpdateFrom(indexed.chapter, saved)) return@withTransaction
                    updatePreparedPages(currentBook, currentChapter, pages, saved.sourceVersion)
                }
            }
        }

    suspend fun removeOffline(bookId: String, chapterId: String) = offlineChanges.withLock {
        val indexed = chapterIndex(bookId, chapterId)
        if (indexed.isRemote) remote.deleteOffline(indexed.chapter.id)
    }

    suspend fun clearOrdinaryCache() {
        images.pageThumbnails.clear()
        remote.clearCache()
    }

    fun recordOpened(opened: OpenedChapter, enteredAt: ReadingAnchor? = null) {
        enqueueWrite {
            val book = bookFor(opened) ?: return@enqueueWrite
            val chapter = dao.chapter(book.id, opened.chapter.id) ?: return@enqueueWrite
            val readAt = maxOf(System.currentTimeMillis(), (dao.latestReadAt() ?: 0) + 1)
            val saved = dao.chapterProgress(book.id, chapter.sourceKey)
            if (saved != null && opened.start == ChapterStart.Resume && enteredAt == null) {
                dao.putProgress(saved.copy(updatedAt = readAt))
            } else {
                writeProgress(opened, chapter, enteredAt ?: opened.anchor, readAt)
            }
            dao.markRead(book.id, chapter.sourceKey, readAt)
        }
    }

    fun saveAnchor(opened: OpenedChapter, anchor: ReadingAnchor) {
        enqueueWrite {
            val book = bookFor(opened) ?: return@enqueueWrite
            val chapter = dao.chapter(book.id, opened.chapter.id) ?: return@enqueueWrite
            val previous = dao.chapterProgress(book.id, chapter.sourceKey)
            val readAt = maxOf(System.currentTimeMillis(), (previous?.updatedAt ?: 0) + 1)
            writeProgress(opened, chapter, anchor, readAt)
        }
    }

    private fun enqueueWrite(write: suspend () -> Unit) {
        // Acquire the lock in event order. Writes must finish even after the ViewModel is cleared.
        writeScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                writes.withLock { database.withTransaction { write() } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e("KaiLibrary", "Unable to save reading position", failure)
            }
        }
    }

    private suspend fun bookFor(opened: OpenedChapter): LibraryBook? {
        val book = opened.book
        return dao.book(book.id)?.takeIf { it.indexedAt == book.indexedAt }
    }

    private suspend fun writeProgress(opened: OpenedChapter, chapter: LibraryChapter, anchor: ReadingAnchor, readAt: Long) {
        val page = opened.page(anchor.pageId) ?: return
        dao.putProgress(LibraryProgress(
            chapter.bookId, chapter.sourceKey, page.sourceKey, page.position, anchor.fraction.readingFraction(), readAt,
        ))
    }

    private suspend fun saveIndex(
        index: IndexedBook,
        expectedIndexedAt: Long? = null,
    ): String {
        if (index.chapters.isEmpty()) throw IOException("这个来源没有可阅读的章节。")
        val sourceKey = documentKey(index.sourceUri)
        return writes.withLock {
            database.withTransaction {
                val previous = dao.bookForSource(sourceKey, index.isArchive)
                if (expectedIndexedAt != null && previous?.indexedAt != expectedIndexedAt) {
                    throw IOException("漫画索引已更新，请重试刷新。")
                }
                replaceIndex(index, sourceKey, previous)
            }
        }
    }

    private suspend fun replaceIndex(index: IndexedBook, sourceKey: String, previous: LibraryBook?): String {
        val bookId = previous?.id ?: index.id
        val content = rebuildChapters(index, bookId, previous)
        val existingProgress = dao.bookProgress(bookId).associateBy(LibraryProgress::chapterKey)
        val legacyHistory = legacy.takeUnless { wasLegacyBookRemoved(sourceKey) }
        val progress = content.mapNotNull { (chapter, pages) ->
            val saved = existingProgress[chapter.sourceKey]
                ?: dao.latestProgressForSource(chapter.sourceKey)
                ?: legacyHistory?.progress(bookId, chapter.sourceKey)
                ?: return@mapNotNull null
            val pagePosition = pages.indexOfFirst { it.sourceKey == saved.pageKey }
            saved.copy(bookId = bookId, pagePosition = pagePosition.takeIf { it >= 0 } ?: saved.pagePosition)
        }
        val chapters = content.map(IndexedChapter::chapter)
        val newestProgress = progress.maxByOrNull(LibraryProgress::updatedAt)
        val openedInLegacy = sourceKey == legacyHistory?.lastChapterKey &&
            (newestProgress?.updatedAt ?: 0) <= LEGACY_LAST_READ_AT
        val legacyChapter = if (openedInLegacy) {
            chapters.firstOrNull { it.sourceKey == sourceKey } ?: chapters.first()
        } else {
            null
        }
        val lastChapterKey = previous?.lastChapterKey ?: legacyChapter?.sourceKey ?: newestProgress?.chapterKey
        val lastReadAt = previous?.lastReadAt ?: if (openedInLegacy) LEGACY_LAST_READ_AT else newestProgress?.updatedAt
        val cover = if (needsCoverPage(index.cover.id)) {
            content.firstNotNullOfOrNull { it.pages.firstOrNull()?.image } ?: LibraryImage(index.cover)
        } else {
            LibraryImage(index.cover)
        }
        val book = LibraryBook(
            id = bookId,
            sourceKey = sourceKey,
            sourceUri = index.sourceUri,
            isArchive = index.isArchive,
            name = index.name,
            cover = cover,
            chapterCount = chapters.size,
            pageCount = chapters.sumOf(LibraryChapter::pageCount),
            indexedAt = maxOf(System.currentTimeMillis(), (previous?.indexedAt ?: 0) + 1),
            lastChapterKey = lastChapterKey,
            lastReadAt = lastReadAt,
            isFavorite = previous?.isFavorite ?: false,
        )
        dao.putBook(book)
        dao.deleteChapters(bookId)
        dao.putChapters(chapters)
        for ((_, pages) in content) dao.putPages(pages)
        dao.putProgress(progress)
        return bookId
    }

    private suspend fun rebuildChapters(index: IndexedBook, bookId: String, previous: LibraryBook?): List<IndexedChapter> {
        val canReuseRemoteIndex = previous != null && RemoteLocation.fromId(index.sourceUri) != null
        val previousChapters = if (canReuseRemoteIndex) dao.chapters(bookId).associateBy(LibraryChapter::id) else emptyMap()
        val archiveWithoutPageTable = index.isArchive && isRemoteCoverPlaceholder(index.cover.id) &&
            index.chapters.singleOrNull()?.pages?.isEmpty() == true
        if (archiveWithoutPageTable && previousChapters.values.any { it.pageCount > 0 }) {
            // 服务器暂时不能提供分段索引时，保留旧章节标识，已保存的章节和书签仍可定位。
            return previousChapters.values.map { IndexedChapter(it, dao.pages(bookId, it.id)) }
        }
        val currentChapters = index.chapters.mapIndexed { position, source ->
            val chapter = LibraryChapter(
                bookId, source.id, chapterSourceKey(source.id), source.name, position, source.pages.size, source.sourceVersion,
            )
            val priorChapter = previousChapters[chapter.id]
            if (priorChapter != null && canReuseUnopenedPages(source, priorChapter)) {
                val carriedIndex = chapter.copy(pageCount = priorChapter.pageCount, sourceVersion = priorChapter.sourceVersion)
                IndexedChapter(carriedIndex, dao.pages(bookId, chapter.id))
            } else {
                IndexedChapter(chapter, indexedPages(chapter, source.pages))
            }
        }
        if (previousChapters.isEmpty()) return currentChapters

        val currentIds = currentChapters.mapTo(HashSet()) { it.chapter.id }
        return buildList {
            addAll(currentChapters)
            for (chapter in previousChapters.values) {
                // A server-side deletion must leave a chapter the reader explicitly saved accessible.
                if (chapter.id in currentIds || !remote.hasOffline(chapter.id)) continue
                add(IndexedChapter(chapter.copy(position = size), dao.pages(bookId, chapter.id)))
            }
        }
    }

    private suspend fun updatePreparedPages(
        book: LibraryBook,
        chapter: LibraryChapter,
        pages: List<LibraryPage>,
        sourceVersion: String?,
    ) {
        val hasSameIndex = chapter.sourceVersion == sourceVersion && chapter.pageCount == pages.size
        if (hasSameIndex && dao.pages(book.id, chapter.id) == pages) return

        val useFirstPageAsCover = needsCoverPage(book.cover.id) || dao.hasPage(book.id, book.cover.id)
        dao.deletePages(book.id, chapter.id)
        dao.putPages(pages)
        dao.updateChapterIndex(book.id, chapter.id, pages.size, sourceVersion)
        val cover = if (useFirstPageAsCover) dao.firstPage(book.id)?.image ?: book.cover else book.cover
        dao.putBook(book.copy(cover = cover, pageCount = book.pageCount - chapter.pageCount + pages.size))

        val progress = dao.chapterProgress(book.id, chapter.sourceKey) ?: return
        val page = pages.firstOrNull { it.sourceKey == progress.pageKey } ?: return
        if (progress.pagePosition != page.position) dao.putProgress(progress.copy(pagePosition = page.position))
    }

    companion object {
        @Volatile private var instance: LibraryRepository? = null

        fun get(context: Context): LibraryRepository = instance ?: synchronized(this) {
            instance ?: LibraryRepository(context.applicationContext).also { instance = it }
        }
    }
}

private data class IndexedChapter(val chapter: LibraryChapter, val pages: List<LibraryPage>)

private fun legacyRemovalKey(sourceKey: String): String = "removed-book/$sourceKey"

private data class ChapterIndex(
    val book: LibraryBook,
    val chapter: LibraryChapter,
    val pages: List<LibraryPage>,
    val progress: LibraryProgress?,
    val isRemote: Boolean,
) {
    fun readerChapter(): LocalChapter =
        LocalChapter(chapter.id, chapter.name, pages.map { it.image.readerPage() }, chapter.sourceVersion)
}

private fun LibraryChapter.canUpdateFrom(indexed: LibraryChapter, prepared: LocalChapter): Boolean =
    sourceVersion == indexed.sourceVersion || sourceVersion == prepared.sourceVersion

internal fun canReuseUnopenedPages(discovered: LocalChapter, previous: LibraryChapter): Boolean =
    discovered.pages.isEmpty() && previous.pageCount > 0 && matchesSourceVersion(discovered.sourceVersion, previous.sourceVersion)

internal fun canUpdateFromOffline(indexedVersion: String?, offlineVersion: String?): Boolean =
    indexedVersion == null || matchesSourceVersion(indexedVersion, offlineVersion)

private fun matchesSourceVersion(expected: String?, actual: String?): Boolean {
    if (expected == null || actual == null) return false
    if (expected == actual) return true
    val requested = RemoteVersion.decode(expected) ?: return false
    val available = RemoteVersion.decode(actual) ?: return false
    return requested.matches(available)
}

private fun needsCoverPage(id: String): Boolean = id.isBlank() || isRemoteCoverPlaceholder(id)

private fun indexedPages(chapter: LibraryChapter, pages: List<ReaderPage>): List<LibraryPage> =
    pages.mapIndexed { position, page ->
        LibraryPage(chapter.bookId, chapter.id, pageSourceKey(page.id), position, LibraryImage(page))
    }

internal fun resolveAnchor(pages: List<LibraryPage>, progress: LibraryProgress?): ReadingAnchor {
    if (progress != null) {
        val page = pages.firstOrNull { it.sourceKey == progress.pageKey }
        if (page != null) return ReadingAnchor(page.image.id, progress.pageFraction.readingFraction())
    }
    val fallback = (progress?.pagePosition ?: 0).coerceIn(0, pages.lastIndex)
    return ReadingAnchor(pages[fallback].image.id, 0.0)
}

internal fun resolveOpeningAnchor(
    pages: List<LibraryPage>,
    progress: LibraryProgress?,
    start: ChapterStart,
): ReadingAnchor {
    if (start is ChapterStart.AtPage) {
        val target = pages.firstOrNull { it.sourceKey == start.sourceKey }
            ?: throw IOException("这页已移动或无法读取，请刷新漫画后重试。")
        return ReadingAnchor(target.image.id, 0.0)
    }
    if (pages.isEmpty()) throw IOException("本章没有可读的 JPG、PNG 或 WebP 图片。")
    if (start == ChapterStart.End) return ReadingAnchor(pages.last().image.id, 1.0)
    return resolveAnchor(pages, progress.takeIf { start == ChapterStart.Resume })
}
