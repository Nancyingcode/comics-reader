package io.github.kai.reader

import java.io.Closeable
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteLibraryIndexTest {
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
}
