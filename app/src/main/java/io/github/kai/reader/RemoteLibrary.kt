package io.github.kai.reader

import android.content.Context
import android.os.CancellationSignal
import android.os.storage.StorageManager
import android.util.LruCache
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal class RemoteOpenedChapter(
    val chapter: LocalChapter,
    val isOffline: Boolean,
    private val release: Closeable? = null,
) : Closeable {
    override fun close() {
        release?.close()
    }
}

internal data class WebDavDirectory(val location: RemoteLocation, val entries: List<RemoteDavEntry>)

internal enum class RemoteReadMode { Default, Online, Offline }

internal open class RemoteOfflineRequired(message: String = "此压缩包无法按页读取，请保存离线后阅读。") : IOException(message)

internal class RemoteImageTooLarge : RemoteOfflineRequired("此漫画页超出在线读取的大小上限，请保存离线后阅读。")

internal class RemoteLibrary(context: Context, private val archives: LocalArchives) {
    private val space = AndroidRemoteSpaceAllocator(
        checkNotNull(context.getSystemService(StorageManager::class.java)), context.filesDir,
    )
    private val client = RemoteTransport(spaceAllocator = space)
    private val rangeArchives = RemoteRangeArchives(client)
    private val accounts = RemoteAccounts(File(context.noBackupFilesDir, "reader-webdav"))
    // Active temporary files cannot live in cacheDir: allocating space may make Android evict them.
    private val content = RemoteContentStore(
        File(context.cacheDir, "reader-remote"),
        File(context.filesDir, "reader-offline"),
        parts = File(context.noBackupFilesDir, "reader-remote-downloads"),
    )
    private val fileLocks = Array(64) { Mutex() }
    private val offlineLocks = Array(32) { Mutex() }
    private val archivePageLocks = Array(32) { Mutex() }
    private val onlinePageSlots = Semaphore(2)
    private val onlinePages = object : LruCache<Pair<String, String?>, OnlinePage>(16 * 1024 * 1024) {
        override fun sizeOf(key: Pair<String, String?>, value: OnlinePage): Int = value.bytes.size
    }

    suspend fun savedWebDavConnections(): List<SavedWebDavConnection> = readOn(Dispatchers.IO) {
        accounts.savedConnections()
    }

    suspend fun connectWebDav(server: String, rootPath: String, username: String, password: String): WebDavDirectory {
        val root = webDavRoot(server, rootPath)
        val name = username.trim()
        if (name.contains(':') || name.any(Char::isISOControl) || name.length > 1024 || password.length > 4096) {
            throw IOException("WebDAV 用户名或密码格式无效。")
        }
        val account = RemoteAccount(root, name, password)
        val entries = client.list(RemoteLocation(root), account)
        val location = readOn(Dispatchers.IO) { signal ->
            signal.throwIfCanceled()
            accounts.put(account)
        }
        return WebDavDirectory(location, entries.map { entry ->
            entry.copy(location = entry.location.copy(accountId = location.accountId))
        })
    }

    suspend fun listWebDav(folder: RemoteLocation): List<RemoteDavEntry> {
        val account = accountFor(folder) ?: throw IOException("请先连接 WebDAV 来源。")
        return client.list(folder, account)
    }

    suspend fun indexWebDav(entry: RemoteDavEntry, onProgress: (RemoteDownloadProgress) -> Unit = {}): IndexedBook {
        if (entry.isDirectory) return indexDavFolder(entry.location, entry.name, onProgress)
        if (!entry.isArchive) throw IOException("请选择漫画目录或 CBZ / ZIP 压缩包。")
        return indexWebDavArchive(entry.location, entry.name.archiveTitle(), entry.version)
    }

    suspend fun indexWebDavFolder(folder: RemoteLocation, onProgress: (RemoteDownloadProgress) -> Unit = {}): IndexedBook =
        indexDavFolder(folder, folder.displayName, onProgress)

    suspend fun importDirect(url: String, onProgress: (RemoteDownloadProgress) -> Unit = {}): IndexedBook {
        val location = RemoteLocation(parseRemoteUrl(url))
        return indexArchive(location, location.displayName.archiveTitle(), expected = null, onProgress)
    }

    suspend fun refreshIndex(sourceUri: String, isArchive: Boolean, onProgress: (RemoteDownloadProgress) -> Unit = {}): IndexedBook {
        val location = RemoteLocation.fromId(sourceUri) ?: throw IOException("远程来源地址已失效，请重新添加。")
        if (!isArchive) return indexDavFolder(location, location.displayName, onProgress)
        val entry = if (location.isWebDav) archiveEntry(location) else null
        val title = (entry?.name ?: location.displayName).archiveTitle()
        if (location.isWebDav) return indexWebDavArchive(location, title, entry?.version)
        return indexArchive(location, title, entry?.version, onProgress)
    }

    suspend fun openChapter(
        chapter: LocalChapter,
        onProgress: (RemoteDownloadProgress) -> Unit = {},
        mode: RemoteReadMode = RemoteReadMode.Default,
        prepareArchivePages: Boolean = true,
    ): RemoteOpenedChapter {
        if (mode == RemoteReadMode.Online) return openOnline(chapter, onProgress, false, prepareArchivePages)

        val saved = readOn(Dispatchers.IO, { it?.close() }) { content.offlineChapter(chapter.id) }
        if (mode == RemoteReadMode.Offline) {
            if (saved == null) throw IOException("此章节尚未保存离线，请先下载。")
            return RemoteOpenedChapter(saved.chapterForIndex(chapter), true, saved)
        }
        if (saved != null && chapter.sourceVersion == saved.chapter.sourceVersion) {
            return RemoteOpenedChapter(saved.chapterForIndex(chapter), true, saved)
        }
        try {
            val opened = openOnline(chapter, onProgress, allowCachedArchive = true, prepareArchivePages)
            saved?.close()
            return opened
        } catch (failure: Throwable) {
            val canUseSavedVersion = failure is RemoteUnavailable || failure is RemoteMissing
            if (canUseSavedVersion && saved != null) {
                return RemoteOpenedChapter(saved.chapterForIndex(chapter), true, saved)
            }
            saved?.close()
            throw failure
        }
    }

    suspend fun saveOffline(chapter: LocalChapter, onProgress: (RemoteDownloadProgress) -> Unit = {}): LocalChapter =
        offlineLocks.forId(chapter.id).withLock {
            val part = readOn(Dispatchers.IO, File::deleteRecursively) { content.createOfflinePart() }
            try {
                val archive = ArchiveLocation.fromChapterId(chapter.id)
                if (archive != null && RemoteLocation.fromId(archive.sourceUri)?.isWebDav == true) {
                    saveWebDavArchiveOffline(chapter, archive, part, onProgress)
                } else if (archive != null) {
                    saveArchiveOffline(chapter, archive, part, onProgress)
                } else {
                    saveImagesOffline(chapter, part, onProgress)
                }
            } finally {
                part.deleteRecursively()
            }
        }

    suspend fun hasOffline(chapterId: String): Boolean = readOn(Dispatchers.IO) { content.hasOffline(chapterId) }

    suspend fun hasOfflineSnapshot(chapterId: String): Boolean = readOn(Dispatchers.IO) { content.hasOfflineSnapshot(chapterId) }

    suspend fun offlineSizes(chapterIds: List<String>): Map<String, Long> = readOn(Dispatchers.IO) { signal ->
        buildMap {
            for (id in chapterIds) {
                signal.throwIfCanceled()
                content.offlineSize(id)?.let { put(id, it) }
            }
        }
    }

    fun estimateOfflinePages(chapter: LocalChapter): Long? {
        val archive = ArchiveLocation.fromChapterId(chapter.id) ?: return chapter.offlineImageBytes()
        val location = RemoteLocation.fromId(archive.sourceUri) ?: return null
        val version = RemoteVersion.decode(chapter.sourceVersion) ?: return null
        return rangeArchives.estimateOfflinePages(location, version, chapter.pages)
    }

    suspend fun deleteOffline(chapterId: String) = offlineLocks.forId(chapterId).withLock {
        readOn(Dispatchers.IO) { content.deleteOffline(chapterId) }
    }

    suspend fun clearCache() = readOn(Dispatchers.IO) { signal ->
        onlinePages.evictAll()
        content.clearCache()
        rangeArchives.clearIndexes()
        archives.clearImageCache(signal)
    }

    suspend fun resolvePage(page: ReaderPage, onProgress: (RemoteDownloadProgress) -> Unit): ReaderPage {
        if (page.isWebDav && page.remoteFile == null) {
            val online = onlinePage(page, onProgress)
            return readOn(Dispatchers.IO) { signal ->
                readImageBytesHeader(online.bytes, page, signal)?.copy(remoteVersion = online.version)
                    ?: throw IOException("无法读取远程图片“${page.name}”。")
            }
        }
        val revision = page.rangeRevision()
        if (revision != null) {
            return withArchiveImageFile(page, revision, onProgress) { backed ->
                val sized = readOn(Dispatchers.IO) { signal ->
                    if (backed.isArchiveEntryFile) readImageFileHeader(checkNotNull(backed.remoteFile), backed, signal)
                    else archives.readHeader(checkNotNull(ArchiveLocation.fromPageId(backed.id)), backed, signal)
                } ?: throw IOException("无法读取远程图片“${page.name}”。")
                sized.copy(remoteFile = null, isArchiveEntryFile = false)
            }
        }
        val location = RemoteLocation.fromId(page.id) ?: return page
        val expected = RemoteVersion.decode(page.remoteVersion)
        return fetch(RemoteFileKind.IMAGE, location, expected, onProgress).use { file ->
            prepareImage(page, file)
        }
    }

    suspend fun <T> withImageFile(page: ReaderPage, read: suspend (ReaderPage) -> T): T {
        if (page.remoteFile != null) return read(page)
        if (page.isWebDav) return read(page.copy(remoteBytes = onlinePage(page).bytes))
        val revision = page.rangeRevision()
        if (revision != null) return withArchiveImageFile(page, revision, {}, read)
        val location = RemoteLocation.fromId(page.id) ?: return read(page)
        return fetch(RemoteFileKind.IMAGE, location, RemoteVersion.decode(page.remoteVersion), {}).use { file ->
            read(page.copy(remoteFile = file.file))
        }
    }

    suspend fun <T> withCoverFile(page: ReaderPage, read: suspend (ReaderPage) -> T): T {
        if (isRemoteCoverPlaceholder(page.id)) {
            // 已入库的目录可能只保存了旧占位符，浏览时也可按需找到封面。
            val folder = RemoteLocation.fromId(page.id.removePrefix(REMOTE_COVER_PREFIX))
            if (folder?.displayName?.isComicArchive() == true) throw IOException("保存离线后可查看封面。")
            val cover = folder?.let { previewDavFolderCover(it) } ?: throw IOException("此漫画暂无封面。")
            return withCoverFile(cover, read)
        }
        if (page.remoteFile != null) return read(page)
        val archive = ArchiveLocation.fromPageId(page.id)?.let { RemoteLocation.fromId(it.sourceUri) }
        val image = RemoteLocation.fromId(page.id)
        if (archive == null && image == null) return read(page)

        val expected = RemoteVersion.decode(page.remoteVersion)
        val webDav = page.isWebDav
        val cached = readOn(Dispatchers.IO, { it?.close() }) {
            if (webDav) null
            else if (archive != null) content.cached(RemoteFileKind.ARCHIVE, archive, expected)
            else content.cached(RemoteFileKind.IMAGE, checkNotNull(image), expected)
        }
        cached?.use { return read(page.copy(remoteFile = it.file)) }

        val saved = readOn(Dispatchers.IO, { it?.close() }) { content.offlineCover(page) }
        saved?.use { snapshot ->
            if (archive != null && snapshot.archive != null) {
                return read(page.copy(remoteFile = File(snapshot.directory, RemoteContentStore.OFFLINE_ARCHIVE)))
            }
            snapshot.chapter.pages.firstOrNull { it.id == page.id }?.let { return read(it) }
        }
        if (image != null || webDav && page.rangeRevision() != null) return withImageFile(page, read)
        val revision = page.rangeRevision()
        if (revision != null) return withExtractedArchivePage(page, revision, {}, read)
        throw IOException("压缩包尚未下载，封面暂不可用。")
    }

    suspend fun previewWebDavCover(entry: RemoteDavEntry): ReaderPage? = when {
        entry.isDirectory -> previewDavFolderCover(entry.location)
        entry.isArchive -> previewDavArchiveCover(entry, split = true)
        else -> null
    }

    private suspend fun previewDavFolderCover(location: RemoteLocation): ReaderPage? {
        val entries = listWebDav(location)
        entries.davCover()?.let { return it }
        // 浏览可见条目时只探测首个子章节，避免扫描整个分类目录。
        val firstChapter = entries.firstOrNull { it.isDirectory || it.isArchive } ?: return null
        return if (firstChapter.isDirectory) listWebDav(firstChapter.location).davCover()
        else previewDavArchiveCover(firstChapter, split = false)
    }

    private suspend fun previewDavArchiveCover(entry: RemoteDavEntry, split: Boolean): ReaderPage? {
        val catalog = rangeCatalog(entry.location, entry.name.archiveTitle(), split) ?: run {
            // 浏览书库只读取可分段访问的封面或已有缓存，不为缩略图下载整个压缩包。
            val cached = readOn(Dispatchers.IO, { it?.close() }) {
                val expected = entry.version?.takeIf(RemoteVersion::canMatch)
                content.cached(RemoteFileKind.ARCHIVE, entry.location, expected)?.let { archive ->
                    if (entry.version?.changed(archive.info.version) == true) {
                        archive.close()
                        null
                    } else archive
                }
            } ?: return null
            cached.use { indexedArchive(it, entry.location, entry.name.archiveTitle(), entry.version, split) }
        }
        return catalog.cover ?: catalog.chapters.firstOrNull()?.pages?.firstOrNull()
    }

    suspend fun canPreviewChapter(chapterId: String, sourceVersion: String?): Boolean {
        val location = ArchiveLocation.fromChapterId(chapterId)?.let { RemoteLocation.fromId(it.sourceUri) } ?: return true
        val expected = RemoteVersion.decode(sourceVersion)
        if (expected?.supportsRangeRead() == true) return true
        if (location.isWebDav) return hasOfflineSnapshot(chapterId)
        return readOn(Dispatchers.IO) { cachedPreviewArchive(chapterId, location, expected)?.use { true } ?: false }
    }

    suspend fun <T> withPreviewFile(
        chapterId: String,
        page: ReaderPage,
        online: Boolean,
        read: suspend (ReaderPage) -> T,
    ): T {
        if (page.remoteFile != null) return read(page)
        val archive = ArchiveLocation.fromPageId(page.id)?.let { RemoteLocation.fromId(it.sourceUri) }
        val image = RemoteLocation.fromId(page.id)
        if (archive == null && image == null) return read(page)

        if (page.isWebDav) {
            if (!online) {
                val expected = RemoteVersion.decode(page.remoteVersion)
                val savedArchive = readOn(Dispatchers.IO, { it?.close() }) { content.offlineArchive(chapterId, expected) }
                savedArchive?.use { return read(page.copy(remoteFile = it.file)) }
                val savedPage = readOn(Dispatchers.IO, { it?.close() }) { content.offlineImage(chapterId, page) }
                savedPage?.use { return read(it.page) }
            }
            return withImageFile(page, read)
        }

        if (archive != null) {
            val expected = RemoteVersion.decode(page.remoteVersion)
            val cached = readOn(Dispatchers.IO, { it?.close() }) { cachedPreviewArchive(chapterId, archive, expected) }
            cached?.use { return read(page.copy(remoteFile = it.file)) }
            val revision = page.rangeRevision()
                ?: throw IOException("请先下载压缩包再预览。")
            return withExtractedArchivePage(page, revision, {}, read)
        }
        val saved = readOn(Dispatchers.IO, { it?.close() }) { content.offlineImage(chapterId, page) }
        saved?.use { return read(it.page) }
        return withImageFile(page, read)
    }

    private suspend fun onlinePage(
        page: ReaderPage,
        onProgress: (RemoteDownloadProgress) -> Unit = {},
    ): OnlinePage = fileLocks.forId(page.id).withLock {
        val key = page.id to page.remoteVersion
        onlinePages.get(key)?.let { return@withLock it }
        onlinePageSlots.withPermit {
            val archive = ArchiveLocation.fromPageId(page.id)
            if (archive != null) {
                val revision = page.rangeRevision() ?: throw RemoteOfflineRequired()
                val location = checkNotNull(RemoteLocation.fromId(archive.sourceUri))
                val bytes = rangeArchives.readImage(location, accountFor(location), revision, archive.path, page.archiveVersion, onProgress)
                OnlinePage(bytes, page.remoteVersion).also { onlinePages.put(key, it) }
            } else {
                val location = checkNotNull(RemoteLocation.fromId(page.id))
                val expected = RemoteVersion.decode(page.remoteVersion)
                val (bytes, received) = client.readImage(location, accountFor(location), expected, onProgress)
                val version = if (expected?.canMatch == true) page.remoteVersion else received.encode()
                OnlinePage(bytes, version).also { onlinePages.put(page.id to version, it) }
            }
        }
    }

    private data class OnlinePage(val bytes: ByteArray, val version: String?)

    private fun cachedPreviewArchive(chapterId: String, location: RemoteLocation, expected: RemoteVersion?): RemoteFileLease? =
        content.cached(RemoteFileKind.ARCHIVE, location, expected) ?: content.offlineArchive(chapterId, expected)

    private suspend fun <T> withArchiveImageFile(
        page: ReaderPage,
        version: RemoteVersion,
        onProgress: (RemoteDownloadProgress) -> Unit,
        read: suspend (ReaderPage) -> T,
    ): T {
        val entry = checkNotNull(ArchiveLocation.fromPageId(page.id))
        val location = checkNotNull(RemoteLocation.fromId(entry.sourceUri))
        val whole = readOn(Dispatchers.IO, { it?.close() }) { content.cached(RemoteFileKind.ARCHIVE, location, version) }
        whole?.use { return read(page.copy(remoteFile = it.file)) }
        return withExtractedArchivePage(page, version, onProgress, read)
    }

    private suspend fun <T> withExtractedArchivePage(
        page: ReaderPage,
        version: RemoteVersion,
        onProgress: (RemoteDownloadProgress) -> Unit,
        read: suspend (ReaderPage) -> T,
    ): T {
        val entry = checkNotNull(ArchiveLocation.fromPageId(page.id))
        val location = checkNotNull(RemoteLocation.fromId(entry.sourceUri))
        val key = "${page.id}\n${version.encode()}"
        val lease = archivePageLocks.forId(key).withLock {
            val cached = readOn(Dispatchers.IO, { it?.close() }) { content.cachedArchivePage(key) }
            cached ?: extractArchivePage(key, location, entry, page.archiveVersion, version, onProgress)
        }
        return lease.use { read(page.copy(remoteFile = it.file, isArchiveEntryFile = true)) }
    }

    private suspend fun extractArchivePage(
        key: String,
        location: RemoteLocation,
        entry: ArchiveLocation,
        entryVersion: String?,
        version: RemoteVersion,
        onProgress: (RemoteDownloadProgress) -> Unit,
    ): RemoteFileLease {
        val generation = content.archivePageGeneration()
        val account = accountFor(location)
        val part = readOn(Dispatchers.IO, File::delete) { content.createPart() }
        var keepPart = false
        try {
            val info = rangeArchives.extract(location, account, version, entry.path, entryVersion, part, onProgress)
            val lease = readOn(Dispatchers.IO, RemoteFileLease::close) { signal ->
                validateDownloadedImage(part, signal)
                signal.throwIfCanceled()
                // 若用户在读取期间清掉缓存，正在使用的图片读完即删。
                content.cacheArchivePage(key, part, info, generation) ?: RemoteFileLease(part, info, Closeable { part.delete() })
            }
            keepPart = lease.file == part
            return lease
        } finally {
            if (!keepPart) part.delete()
        }
    }

    private suspend fun indexDavFolder(
        location: RemoteLocation,
        title: String,
        onProgress: (RemoteDownloadProgress) -> Unit,
    ): IndexedBook = indexDavDirectory(location, title, ::listWebDav) { entry ->
        webDavArchiveCatalog(entry.location, entry.name.archiveTitle(), entry.version, split = false)
    }

    private suspend fun indexWebDavArchive(location: RemoteLocation, title: String, version: RemoteVersion?): IndexedBook =
        webDavArchiveCatalog(location, title, version, split = true).toRemoteBook(location, title)

    private suspend fun webDavArchiveCatalog(
        location: RemoteLocation, title: String, version: RemoteVersion?, split: Boolean,
    ): ArchiveCatalog = rangeCatalog(location, title, split) ?: ArchiveCatalog(
        ReaderPage("$REMOTE_COVER_PREFIX${location.id}", title, 0, 0),
        listOf(LocalChapter(ArchiveLocation(location.id, "").chapterId(), title, emptyList(), version?.encode())),
    )

    private suspend fun indexArchive(
        location: RemoteLocation,
        title: String,
        expected: RemoteVersion?,
        onProgress: (RemoteDownloadProgress) -> Unit,
    ): IndexedBook = indexArchiveCatalog(location, title, expected, split = true, onProgress).toRemoteBook(location, title)

    private suspend fun indexArchiveCatalog(
        location: RemoteLocation,
        title: String,
        expected: RemoteVersion?,
        split: Boolean,
        onProgress: (RemoteDownloadProgress) -> Unit,
    ): ArchiveCatalog {
        rangeCatalog(location, title, split)?.let { return it }
        return fetch(RemoteFileKind.ARCHIVE, location, expected, onProgress).use { archive ->
            indexedArchive(archive, location, title, expected, split)
        }
    }

    private suspend fun indexedArchive(
        archive: RemoteFileLease,
        location: RemoteLocation,
        title: String,
        expected: RemoteVersion?,
        split: Boolean,
    ): ArchiveCatalog {
        val catalog = archiveCatalog(archive, location, title, split)
        return catalog.copy(
            cover = catalog.cover?.copy(remoteVersion = archive.info.version.encode()),
            chapters = catalog.chapters.map { it.withArchive(archive, location, expected, attachFile = false) },
        )
    }

    private fun ArchiveCatalog.toRemoteBook(location: RemoteLocation, title: String): IndexedBook {
        val image = cover ?: chapters.firstOrNull()?.pages?.firstOrNull()
            ?: throw IOException("压缩包中没有可读的 JPG、PNG 或 WebP 图片。")
        return IndexedBook(location.id, title, location.id, true, image, chapters)
    }

    private suspend fun openOnline(
        chapter: LocalChapter,
        onProgress: (RemoteDownloadProgress) -> Unit,
        allowCachedArchive: Boolean,
        prepareArchivePages: Boolean,
    ): RemoteOpenedChapter {
        val archived = ArchiveLocation.fromChapterId(chapter.id)
        if (archived == null) return RemoteOpenedChapter(openScatter(chapter), false)
        val location = RemoteLocation.fromId(archived.sourceUri) ?: throw IOException("找不到远程压缩包来源。")
        val ranged = try {
            rangeCatalog(location, chapter.name, split = archived.path.isNotEmpty())
        } catch (failure: RemoteUnavailable) {
            if (location.isWebDav) throw failure
            val opened = openArchiveCopy(chapter, archived, location, onProgress, allowCachedArchive, failure, prepareArchivePages)
            return RemoteOpenedChapter(opened.chapter, false, opened.file)
        }
        if (ranged != null) return RemoteOpenedChapter(ranged.chapterFor(chapter).reuseRangeDimensions(chapter), false)
        if (location.isWebDav) throw RemoteOfflineRequired()
        val opened = openArchiveCopy(chapter, archived, location, onProgress, allowCachedArchive, preparePages = prepareArchivePages)
        return RemoteOpenedChapter(opened.chapter, false, opened.file)
    }

    private suspend fun openScatter(chapter: LocalChapter): LocalChapter {
        val location = RemoteLocation.fromId(chapter.id) ?: throw IOException("找不到远程漫画章节。")
        val index = scatterChapter(location, chapter.name, listWebDav(location))
        if (index.pages.isEmpty()) throw RemoteMissing("此章节没有可读的 JPG、PNG 或 WebP 图片。")
        val previous = chapter.pages.associateBy(ReaderPage::id)
        val pages = index.pages.map { page ->
            val old = previous[page.id]
            val currentVersion = RemoteVersion.decode(page.remoteVersion)
            val previousVersion = RemoteVersion.decode(old?.remoteVersion)
            val canReuseBounds = old != null && old.width > 0 && old.height > 0 && previousVersion != null &&
                currentVersion?.matches(previousVersion) == true
            if (canReuseBounds) checkNotNull(old) else page
        }
        return index.copy(pages = pages)
    }

    private suspend fun openArchiveCopy(
        chapter: LocalChapter,
        archived: ArchiveLocation,
        location: RemoteLocation,
        onProgress: (RemoteDownloadProgress) -> Unit,
        allowCachedArchive: Boolean,
        unavailable: RemoteUnavailable? = null,
        preparePages: Boolean = true,
    ): OpenArchive {
        var expected: RemoteVersion? = null
        val file = try {
            if (unavailable != null) throw unavailable
            expected = if (location.isWebDav) archiveEntry(location).version else null
            fetch(RemoteFileKind.ARCHIVE, location, expected, onProgress)
        } catch (failure: RemoteUnavailable) {
            if (!allowCachedArchive) throw failure
            val requested = expected ?: RemoteVersion.decode(chapter.sourceVersion)
            readOn(Dispatchers.IO, { it?.close() }) {
                content.cached(RemoteFileKind.ARCHIVE, location, requested)
            } ?: throw failure
        }
        try {
            val catalog = archiveCatalog(file, location, chapter.name, split = archived.path.isNotEmpty())
            val current = catalog.chapterFor(chapter)
            val versioned = current.withArchive(file, location, expected, attachFile = preparePages)
            if (!preparePages) return OpenArchive(versioned, file)
            val pages = readOn(Dispatchers.IO) { signal -> archives.prepareFile(file.file, versioned.pages, signal) }
            if (pages.isEmpty()) throw IOException("此章节没有可读的 JPG、PNG 或 WebP 图片。")
            return OpenArchive(versioned.copy(pages = pages), file)
        } catch (failure: Throwable) {
            file.close()
            throw failure
        }
    }

    private suspend fun archiveEntry(location: RemoteLocation): RemoteDavEntry {
        val parent = location.url.resolve(".") ?: throw IOException("压缩包的 WebDAV 路径无效。")
        return listWebDav(location.copy(url = parent)).firstOrNull { entry ->
            entry.isArchive && entry.location.url.folderSegments() == location.url.folderSegments()
        } ?: throw RemoteMissing("远程压缩包不存在或已移动，请刷新来源。")
    }

    private suspend fun archiveCatalog(file: RemoteFileLease, location: RemoteLocation, title: String, split: Boolean): ArchiveCatalog =
        readOn(Dispatchers.IO) { signal ->
            archives.catalogFile(file.file, location.id, title, split, signal).withRootChapterId(location, split)
        }

    private suspend fun rangeCatalog(location: RemoteLocation, title: String, split: Boolean): ArchiveCatalog? {
        val index = rangeArchives.open(location, accountFor(location)) ?: return null
        return withContext(Dispatchers.Default) {
            index.catalog(location.id, title, split).withRootChapterId(location, split)
        }
    }

    private suspend fun saveArchiveOffline(
        chapter: LocalChapter,
        archived: ArchiveLocation,
        part: File,
        onProgress: (RemoteDownloadProgress) -> Unit,
    ): LocalChapter {
        val location = RemoteLocation.fromId(archived.sourceUri) ?: throw IOException("找不到远程压缩包来源。")
        val opened = openArchiveCopy(chapter, archived, location, onProgress, allowCachedArchive = true)
        opened.file.use { file ->
            val snapshot = opened.chapter.withoutBackingFiles()
            return withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                copyVerified(file, File(part, RemoteContentStore.OFFLINE_ARCHIVE), space, context::ensureActive)
                context.ensureActive()
                content.publishOffline(part, snapshot, file.info)
                snapshot
            }
        }
    }

    private suspend fun saveWebDavArchiveOffline(
        chapter: LocalChapter,
        archived: ArchiveLocation,
        part: File,
        onProgress: (RemoteDownloadProgress) -> Unit,
    ): LocalChapter {
        val location = checkNotNull(RemoteLocation.fromId(archived.sourceUri))
        if (archived.path.isNotEmpty()) {
            val ranged = rangeCatalog(location, chapter.name, split = true)?.chapterFor(chapter)
            if (ranged != null) {
                try {
                    val account = accountFor(location)
                    val total = ranged.offlineImageBytes()
                    var bytes = 0L
                    val saved = ranged.pages.mapIndexed { index, page ->
                        val file = File(part, RemoteContentStore.offlineImageName(index))
                        val entry = checkNotNull(ArchiveLocation.fromPageId(page.id))
                        val revision = checkNotNull(page.rangeRevision())
                        val start = bytes
                        val info = rangeArchives.extract(location, account, revision, entry.path, page.archiveVersion, file) {
                            // ZIP 条目的传输量与解压后的占用不同，用已落盘字节累计整体进度。
                            onProgress(RemoteDownloadProgress(start, total))
                        }
                        prepareImage(page, info, file).also {
                            bytes += checkNotNull(info.version.length)
                            onProgress(RemoteDownloadProgress(bytes, total))
                        }
                    }
                    publishImages(part, ranged.copy(pages = saved))
                    return ranged.copy(pages = ranged.pages.zip(saved).map { (page, measured) ->
                        measured.copy(remoteVersion = page.remoteVersion)
                    })
                } catch (_: RemoteOfflineRequired) {
                    // 尾部和条目范围的支持情况可能不同，用户已授权离线保存，可回退到整包下载。
                    withContext(Dispatchers.IO) {
                        part.listFiles().orEmpty().forEach { java.nio.file.Files.delete(it.toPath()) }
                    }
                }
            }
        }
        val expected = archiveEntry(location).version
        val archiveFile = File(part, RemoteContentStore.OFFLINE_ARCHIVE)
        val info = checkNotNull(client.download(location, accountFor(location), archiveFile, null, expected, onProgress))
        val lease = RemoteFileLease(archiveFile, info, Closeable {})
        val catalog = archiveCatalog(lease, location, chapter.name, split = archived.path.isNotEmpty())
        val indexed = catalog.chapterFor(chapter).withArchive(lease, location, expected, attachFile = false)
        return readOn(Dispatchers.IO) { signal ->
            validateDownloadedArchive(archiveFile, signal)
            val pages = archives.prepareFile(archiveFile, indexed.pages, signal)
            if (pages.isEmpty()) throw IOException("此章节没有可阅读的图片。")
            val prepared = indexed.copy(pages = if (archived.path.isEmpty()) pages else {
                pages.map { it.copy(remoteVersion = indexed.sourceVersion) }
            })
            if (archived.path.isEmpty()) {
                content.publishOffline(part, prepared, info)
            } else {
                val saved = archives.copyOfflinePages(archiveFile, pages, part, space, signal)
                java.nio.file.Files.delete(archiveFile.toPath())
                signal.throwIfCanceled()
                content.publishOffline(part, prepared.copy(pages = saved), archive = null)
            }
            prepared
        }
    }

    private suspend fun saveImagesOffline(
        chapter: LocalChapter,
        part: File,
        onProgress: (RemoteDownloadProgress) -> Unit,
    ): LocalChapter {
        val index = openScatter(chapter)
        val sizes = index.pages.mapNotNull { RemoteVersion.decode(it.remoteVersion)?.length }
        val expectedTotal = if (sizes.size == index.pages.size) sizes.sum().takeIf { it >= 0 } else null
        var bytes = 0L
        val pages = index.pages.mapIndexed { position, page ->
            val location = checkNotNull(RemoteLocation.fromId(page.id))
            val start = bytes
            val destination = File(part, RemoteContentStore.offlineImageName(position))
            val info = checkNotNull(client.download(location, accountFor(location), destination, null, RemoteVersion.decode(page.remoteVersion)) { progress ->
                onProgress(RemoteDownloadProgress(start + progress.downloadedBytes, expectedTotal))
            })
            bytes += checkNotNull(info.version.length)
            prepareImage(page, info, destination)
        }
        onProgress(RemoteDownloadProgress(bytes, expectedTotal ?: bytes))
        return index.copy(pages = pages).also { publishImages(part, it) }
    }

    private suspend fun publishImages(part: File, saved: LocalChapter) {
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            content.publishOffline(part, saved, archive = null)
        }
    }

    private suspend fun prepareImage(page: ReaderPage, info: RemoteFileInfo, file: File): ReaderPage = readOn(Dispatchers.IO) { signal ->
        val prepared = readImageFileHeader(file, page, signal)?.copy(remoteVersion = info.version.encode())
            ?: throw IOException("无法读取远程图片“${page.name}”。")
        validateOfflineImage(file, prepared, signal)
        prepared
    }

    private suspend fun prepareImage(page: ReaderPage, file: RemoteFileLease): ReaderPage = readOn(Dispatchers.IO) { signal ->
        readImageFileHeader(file.file, page, signal)?.copy(remoteVersion = file.info.version.encode())
            ?: throw IOException("无法读取远程图片“${page.name}”。")
    }

    private suspend fun fetch(
        kind: RemoteFileKind,
        location: RemoteLocation,
        expected: RemoteVersion?,
        onProgress: (RemoteDownloadProgress) -> Unit,
    ): RemoteFileLease = fileLocks.forId(location.id).withLock {
        var cached = readOn(Dispatchers.IO, { it?.close() }) { content.cached(kind, location, expected?.takeIf(RemoteVersion::canMatch)) }
        try {
            val canUseVersionedImage = kind == RemoteFileKind.IMAGE && expected?.canMatch == true && cached != null
            if (canUseVersionedImage) {
                return@withLock checkNotNull(cached).also { file ->
                    val bytes = file.info.version.length
                    onProgress(RemoteDownloadProgress(bytes ?: 0, bytes))
                    cached = null
                }
            }
            val account = accountFor(location)
            val part = readOn(Dispatchers.IO, File::delete) { content.createPart() }
            try {
                val info = client.download(location, account, part, cached?.info, expected, onProgress)
                if (info == null) {
                    return@withLock checkNotNull(cached).also { file ->
                        val bytes = file.info.version.length
                        onProgress(RemoteDownloadProgress(bytes ?: 0, bytes))
                        cached = null
                    }
                }
                readOn(Dispatchers.IO, RemoteFileLease::close) { signal ->
                    if (kind == RemoteFileKind.ARCHIVE) validateDownloadedArchive(part, signal)
                    else validateDownloadedImage(part, signal)
                    signal.throwIfCanceled()
                    content.cache(kind, location, part, info)
                }
            } finally {
                part.delete()
            }
        } finally {
            cached?.close()
        }
    }

    private suspend fun accountFor(location: RemoteLocation): RemoteAccount? = readOn(Dispatchers.IO) {
        accounts.forLocation(location)
    }

    private data class OpenArchive(val chapter: LocalChapter, val file: RemoteFileLease)
}

private const val REMOTE_COVER_PREFIX = "kai-remote-cover:"

internal fun isRemoteCoverPlaceholder(pageId: String): Boolean = pageId.startsWith(REMOTE_COVER_PREFIX)

internal suspend fun indexDavDirectory(
    location: RemoteLocation,
    title: String,
    list: suspend (RemoteLocation) -> List<RemoteDavEntry>,
    readArchive: suspend (RemoteDavEntry) -> ArchiveCatalog,
): IndexedBook {
    val entries = list(location)
    val direct = scatterChapter(location, title, entries)
    if (direct.pages.isNotEmpty()) {
        return IndexedBook(location.id, title, location.id, false, entries.davCover() ?: direct.pages.first(), listOf(direct))
    }

    var chapterCover: ReaderPage? = null
    val chapters = buildList {
        for (entry in entries) {
            val chapter = when {
                entry.isDirectory -> LocalChapter(entry.location.id, entry.name, emptyList())
                entry.isArchive -> {
                    val id = ArchiveLocation(entry.location.id, "").chapterId()
                    val version = entry.version?.takeIf(RemoteVersion::hasValidator)?.encode()
                    LocalChapter(id, entry.name.archiveTitle(), emptyList(), version)
                }
                else -> continue
            }
            // 首次打开详情需要首章的页表，后续章节仍按需加载。
            if (isNotEmpty()) {
                add(chapter)
            } else if (entry.isDirectory) {
                val images = list(entry.location)
                val indexed = scatterChapter(entry.location, entry.name, images)
                if (indexed.pages.isEmpty()) continue
                chapterCover = images.davCover()
                add(indexed)
            } else {
                val catalog = readArchive(entry)
                val indexed = catalog.chapters.firstOrNull() ?: continue
                chapterCover = catalog.cover
                add(indexed)
            }
        }
    }
    val firstPage = chapterCover ?: chapters.firstOrNull()?.pages?.firstOrNull()
        ?: throw IOException("此目录没有可阅读的漫画图片或压缩包。")
    return IndexedBook(location.id, title, location.id, false, entries.davCover() ?: chapterCover ?: firstPage, chapters)
}

internal fun List<RemoteDavEntry>.davCover(): ReaderPage? {
    val images = asSequence().filter { it.isImage }
    return (images.firstOrNull { isCoverImage(it.location.displayName) } ?: images.firstOrNull())?.readerPage()
}

private fun scatterChapter(location: RemoteLocation, title: String, entries: List<RemoteDavEntry>): LocalChapter {
    val pages = entries.filter { it.isImage && !isCoverImage(it.location.displayName) }.map { it.readerPage() }
    val version = remoteDigest(pages.joinToString("\n") { "${it.id}\t${it.remoteVersion.orEmpty()}" })
    return LocalChapter(location.id, title, pages, version)
}

private fun RemoteDavEntry.readerPage(): ReaderPage = ReaderPage(location.id, name, 0, 0, remoteVersion = version?.encode())

internal fun LocalChapter.offlineImageBytes(): Long? {
    if (pages.isEmpty()) return null
    var total = 0L
    for (page in pages) {
        val length = if (ArchiveLocation.fromPageId(page.id) != null) {
            page.archiveVersion?.substringBefore(':')?.toLongOrNull()
        } else RemoteVersion.decode(page.remoteVersion)?.length
        if (length == null || length <= 0 || length > Long.MAX_VALUE - total) return null
        total += length
    }
    return total
}

private fun Array<Mutex>.forId(id: String): Mutex = this[Math.floorMod(id.hashCode(), size)]

private fun ReaderPage.rangeRevision(): RemoteVersion? = RemoteVersion.decode(remoteVersion)?.takeIf(RemoteVersion::supportsRangeRead)

private fun RemoteVersion.supportsRangeRead(): Boolean =
    rangeUrlKey != null && etag.asStrongEntityTag() != null && (length ?: 0) > 0

internal fun RemoteOfflineLease.chapterForIndex(indexed: LocalChapter): LocalChapter {
    val archiveInfo = archive ?: return chapter
    val revision = indexed.sourceVersion ?: return chapter
    // Range 索引和整包快照可能用不同形式记录同一版本；只有验证通过才能复用最新的名称和页序。
    val matchesEdition = revision == chapter.sourceVersion || RemoteVersion.decode(revision)?.let(archiveInfo::matches) == true
    if (!matchesEdition) return chapter
    val renamed = chapter.copy(name = indexed.name)
    if (indexed.pages.isEmpty()) return renamed

    val savedPages = chapter.pages.associateBy(ReaderPage::id)
    val pages = indexed.pages.map { page ->
        val saved = savedPages[page.id] ?: return renamed
        saved.copy(name = page.name)
    }
    return renamed.copy(pages = pages)
}

private fun ArchiveCatalog.chapterFor(chapter: LocalChapter): LocalChapter = chapters.firstOrNull { it.id == chapter.id }
    ?: throw RemoteMissing("远程压缩包内的章节已移动，请刷新这部漫画。")

private fun ArchiveCatalog.withRootChapterId(location: RemoteLocation, split: Boolean): ArchiveCatalog {
    if (!split) return this
    val wholePackage = ArchiveLocation(location.id, "").chapterId()
    val rootChapter = ArchiveLocation(location.id, "\u0000").chapterId()
    // 单包书的根章可以与子目录并存，必须和作品目录中的整包一章使用不同的标识。
    return copy(chapters = chapters.map { if (it.id == wholePackage) it.copy(id = rootChapter) else it })
}

private fun LocalChapter.reuseRangeDimensions(previous: LocalChapter): LocalChapter {
    if (sourceVersion != previous.sourceVersion) return this
    val measured = previous.pages.associateBy(ReaderPage::id)
    return copy(pages = pages.map { page ->
        val old = measured[page.id]
        if (old == null || old.remoteVersion != page.remoteVersion) page else page.copy(
            width = old.width, height = old.height, isBaselineJpeg = old.isBaselineJpeg,
        )
    })
}

private fun LocalChapter.withArchive(
    file: RemoteFileLease,
    location: RemoteLocation,
    expected: RemoteVersion?,
    attachFile: Boolean,
): LocalChapter {
    val actual = file.info.version
    val chapterVersion = when {
        !location.isWebDav -> RemoteVersion(length = actual.length, sha256 = actual.sha256)
        expected?.hasValidator == true && expected.matches(actual) -> expected
        actual.hasValidator -> actual.copy(sha256 = null)
        else -> actual
    }
    return copy(
        pages = pages.map { page ->
            page.copy(remoteVersion = actual.encode(), remoteFile = if (attachFile) file.file else null)
        },
        sourceVersion = chapterVersion.encode(),
    )
}

private fun LocalChapter.withoutBackingFiles(): LocalChapter = copy(pages = pages.map { it.copy(remoteFile = null) })

private fun validateDownloadedImage(file: File, signal: CancellationSignal) {
    signal.throwIfCanceled()
    val bounds = file.inputStream().buffered().use(::readImageBounds)
    if (bounds == null) throw IOException("下载的文件不是可读的 JPG、PNG 或 WebP 图片。")
}

internal fun copyVerified(
    source: RemoteFileLease,
    destination: File,
    allocator: RemoteSpaceAllocator,
    checkCancellation: () -> Unit,
) {
    val expected = checkNotNull(source.info.version.length)
    val writes = RemoteWriteFailures("可用空间不足，无法保存离线章节。")
    val sha = MessageDigest.getInstance("SHA-256")
    var copied = 0L
    source.file.inputStream().buffered().use { input ->
        val stream = writes.handle { destination.outputStream() }
        writes.protect(stream).use { checkedOutput ->
            // Keep the source open while allocating: Android may unlink the cached path to reclaim space.
            checkCancellation()
            writes.handle { stream.allocateRemoteBytes(allocator, expected) }
            checkCancellation()
            val output = checkedOutput.buffered()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                checkCancellation()
                val size = input.read(buffer)
                if (size < 0) break
                if (copied + size > expected) throw IOException("远程缓存文件已损坏，请重新下载。")
                output.write(buffer, 0, size)
                sha.update(buffer, 0, size)
                copied += size
            }
            output.flush()
            checkCancellation()
            writes.handle { stream.fd.sync() }
        }
    }
    if (copied != expected || sha.digest().remoteHex() != source.info.version.sha256) {
        throw IOException("远程缓存文件已损坏，请重新下载。")
    }
}
