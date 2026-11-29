package io.github.kai.reader

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LibraryAnchorTest {
    @Test
    fun `a selected page starts at its top instead of restoring the previous page`() {
        val pages = listOf(page("second", "second-file", 0), page("first", "first-file", 1))
        val saved = LibraryProgress("book", "chapter", "second-file", 0, 0.6, 1)

        assertEquals(ReadingAnchor("first", 0.0), resolveOpeningAnchor(pages, saved, ChapterStart.AtPage("first-file")))
        assertEquals(ReadingAnchor("second", 0.6), resolveOpeningAnchor(pages, saved, ChapterStart.Resume))
        assertThrows(IOException::class.java) {
            resolveOpeningAnchor(pages, saved, ChapterStart.AtPage("deleted-file"))
        }
    }

    @Test
    fun `reordered page under a different tree grant keeps its fraction`() {
        val pages = listOf(page("different", "different", 0), page("new-grant", "same-file", 1))
        val saved = LibraryProgress("book", "chapter", "same-file", 0, 0.63, 1)

        assertEquals(ReadingAnchor("new-grant", 0.63), resolveAnchor(pages, saved))
    }

    @Test
    fun `missing page falls back to the closest available page start`() {
        val pages = listOf(page("first", "first-file", 0), page("last", "last-file", 1))
        val saved = LibraryProgress("book", "chapter", "removed-file", 12, 0.63, 1)

        assertEquals(ReadingAnchor("last", 0.0), resolveAnchor(pages, saved))
    }

    @Test
    fun `missing legacy page without an ordinal starts at the first page`() {
        val pages = listOf(page("first", "first-file", 0), page("second", "second-file", 1))
        val saved = LibraryProgress("book", "chapter", "removed-file", null, 0.63, 1)

        assertEquals(ReadingAnchor("first", 0.0), resolveAnchor(pages, saved))
    }

    private fun page(id: String, sourceKey: String, position: Int) =
        LibraryPage("book", "chapter", sourceKey, position, LibraryImage(id, id, 100, 100, false))
}
