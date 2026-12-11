package io.github.kai.reader

import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteLibraryIndexTest {
    @Test
    fun `a folder of images uses the explicit cover and keeps it out of the page count`() = runBlocking {
        val root = RemoteLocation("https://example.com/manga/".toHttpUrl(), "account")
        val first = davEntry(root, "01.jpg")
        val second = davEntry(root, "02.png")
        val cover = davEntry(root, "cover.jpg")
        val book = indexDavDirectory(root, "Manga", { listOf(first, second, cover) }) {
            error("A manga with root pages does not open an archive")
        }

        assertEquals(cover.location.id, book.cover.id)
        assertEquals(listOf(first.location.id, second.location.id), book.chapters.single().pages.map { it.id })
    }

    @Test
    fun `import indexes the first readable chapter and leaves later directories lazy`() = runBlocking {
        val root = RemoteLocation("https://example.com/manga/".toHttpUrl(), "account")
        val empty = davEntry(root, "00/", isDirectory = true)
        val first = davEntry(root, "01/", isDirectory = true)
        val second = davEntry(root, "02/", isDirectory = true)
        val page = davEntry(first.location, "001.webp")
        val lists = mutableListOf<RemoteLocation>()
        val book = indexDavDirectory(root, "Manga", { folder ->
            lists += folder
            when (folder) {
                root -> listOf(empty, first, second)
                empty.location -> emptyList()
                first.location -> listOf(page)
                else -> error("Later chapters should be listed on demand")
            }
        }) { error("No archive chapters") }

        assertEquals(listOf(root, empty.location, first.location), lists)
        assertEquals(listOf(first.location.id, second.location.id), book.chapters.map { it.id })
        assertEquals(page.location.id, book.chapters.first().pages.single().id)
        assertEquals(page.location.id, book.cover.id)
        assertTrue(book.chapters.last().pages.isEmpty())
    }

    @Test
    fun `chapter archives in a folder supply a cover and page index on import`() = runBlocking {
        val root = RemoteLocation("https://example.com/manga/".toHttpUrl(), "account")
        val first = davEntry(root, "01.cbz")
        val second = davEntry(root, "02.zip")
        val chapterId = ArchiveLocation(first.location.id, "").chapterId()
        val page = ReaderPage(ArchiveLocation(first.location.id, "1.jpg").pageId(), "1.jpg", 0, 0)
        val cover = ReaderPage(ArchiveLocation(first.location.id, "cover.jpg").pageId(), "cover.jpg", 0, 0)
        val book = indexDavDirectory(root, "Manga", { listOf(first, second) }) {
            assertEquals(first, it)
            ArchiveCatalog(cover, listOf(LocalChapter(chapterId, "01", listOf(page))))
        }

        assertEquals(cover, book.cover)
        assertEquals(chapterId, book.chapters.first().id)
        assertEquals(listOf(page), book.chapters.first().pages)
        assertEquals(ArchiveLocation(second.location.id, "").chapterId(), book.chapters.last().id)
        assertTrue(book.chapters.last().pages.isEmpty())
    }

    @Test
    fun `a directory with only empty chapter folders cannot be imported as a blank manga`() {
        val root = RemoteLocation("https://example.com/manga/".toHttpUrl(), "account")
        val empty = davEntry(root, "00/", isDirectory = true)

        assertThrows(IOException::class.java) {
            runBlocking {
                indexDavDirectory(root, "Manga", { if (it == root) listOf(empty) else emptyList() }) {
                    error("No archive chapters")
                }
            }
        }
    }

    @Test
    fun `a remote chapter keeps its counted pages only for the discovered version`() {
        val chapter = LibraryChapter("book", "chapter", "chapter", "Chapter", 0, 42, "edition-a")
        val unopened = LocalChapter("chapter", "Chapter", emptyList(), "edition-a")

        assertTrue(canReuseUnopenedPages(unopened, chapter))
        assertFalse(canReuseUnopenedPages(unopened.copy(sourceVersion = "edition-b"), chapter))
        assertFalse(canReuseUnopenedPages(unopened.copy(sourceVersion = null), chapter))
        assertFalse(canReuseUnopenedPages(unopened.copy(sourceVersion = null), chapter.copy(sourceVersion = null)))
    }

    @Test
    fun `a DAV listing can match the downloaded revision with only its etag`() {
        val listed = RemoteVersion(etag = "\"ed-1\"")
        val downloaded = listed.copy(length = 431L, sha256 = "a".repeat(64))
        val chapter = LibraryChapter("book", "chapter", "chapter", "Chapter", 0, 42, downloaded.encode())
        val unopened = LocalChapter("chapter", "Chapter", emptyList(), listed.encode())

        assertTrue(canReuseUnopenedPages(unopened, chapter))
        assertTrue(canUpdateFromOffline(listed.encode(), downloaded.encode()))
    }

    @Test
    fun `opening a previous offline edition cannot replace a newer indexed chapter`() {
        assertFalse(canUpdateFromOffline("edition-b", "edition-a"))
        assertTrue(canUpdateFromOffline("edition-a", "edition-a"))
        assertTrue(canUpdateFromOffline(null, "edition-a"))
    }

    @Test
    fun `refreshed names and order apply to the matching offline archive while its page files stay usable`() {
        val file = File("archive.zip")
        val savedVersion = RemoteVersion(etag = "\"ed-1\"", length = 123, sha256 = "a".repeat(64))
        val info = RemoteFileInfo(savedVersion, "b".repeat(64))
        val first = ReaderPage("first", "??2.jpg", 80, 120, true, "10:123", savedVersion.encode(), file)
        val second = first.copy(id = "second", name = "??1.jpg", width = 240)
        val saved = LocalChapter("chapter", "??1??", listOf(first, second), savedVersion.encode())
        val lease = RemoteOfflineLease(file, saved, info, Closeable {})
        val range = RemoteVersion(etag = savedVersion.etag, length = savedVersion.length, rangeUrlKey = info.effectiveUrlKey)
        val indexed = LocalChapter("chapter", "第1话", listOf(
            ReaderPage(second.id, "第1页.jpg", 0, 0), ReaderPage(first.id, "第2页.jpg", 0, 0),
        ), range.encode())

        val expected = saved.copy(name = "第1话", pages = listOf(second.copy(name = "第1页.jpg"), first.copy(name = "第2页.jpg")))
        assertEquals(expected, lease.chapterForIndex(indexed))
        assertEquals(expected, lease.chapterForIndex(indexed.copy(sourceVersion = saved.sourceVersion)))
        assertEquals(saved.copy(name = indexed.name), lease.chapterForIndex(indexed.copy(pages = emptyList())))
        assertEquals(saved.copy(name = indexed.name), lease.chapterForIndex(indexed.copy(pages = listOf(first.copy(id = "missing")))))
        assertEquals(saved, lease.chapterForIndex(indexed.copy(sourceVersion = range.copy(etag = "\"ed-2\"").encode())))
        assertEquals(saved, lease.chapterForIndex(indexed.copy(sourceVersion = range.copy(rangeUrlKey = "c".repeat(64)).encode())))
    }

    @Test
    fun `image index preserves the validator needed to read the selected edition`() {
        val page = ReaderPage("page", "002.jpg", 0, 0, remoteVersion = "edition-a")

        assertEquals(page, LibraryImage(page).readerPage())
    }

    private fun davEntry(parent: RemoteLocation, name: String, isDirectory: Boolean = false): RemoteDavEntry =
        RemoteDavEntry(parent.copy(url = checkNotNull(parent.url.resolve(name))), name.trimEnd('/'), isDirectory)
}
