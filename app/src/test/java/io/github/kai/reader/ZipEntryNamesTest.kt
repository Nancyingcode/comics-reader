package io.github.kai.reader

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import org.apache.commons.compress.archivers.zip.UnicodePathExtraField
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZipEntryNamesTest {
    @Test
    fun readsValidatedUnicodePathFromTheCentralDirectory() {
        val path = "第1话/0001.jpg"
        val entry = ZipArchiveEntry(path).apply { addExtraField(unicodePath(path)) }
        val bytes = zipWithNames(gbk, entry to byteArrayOf(1))

        openCentralDirectory(SeekableInMemoryByteChannel(bytes)).use { zip ->
            val parsed = zip.entries.nextElement()
            assertFalse(parsed.generalPurposeBit.usesUTF8ForNames())
            assertArrayEquals(path.toByteArray(gbk), parsed.rawName)
            assertEquals("??1??/0001.jpg", parsed.name)
            assertEquals(path, parsed.displayPath())
        }
    }

    @Test
    fun readsBig5ChapterAndPageWithBackslashBytesInsideCharacters() {
        val big5 = Charset.forName("Big5")
        val path = "許/許.jpg"
        val payload = byteArrayOf(1, 4, 9)
        val entry = ZipArchiveEntry(path).apply {
            addExtraField(UnicodePathExtraField(path, path.toByteArray(big5)))
        }
        val bytes = zipWithNames(big5, entry to payload)

        openCentralDirectory(SeekableInMemoryByteChannel(bytes)).use { zip ->
            val chapter = zip.catalog("source", "漫画", true) {}.chapters.single()
            assertEquals("許", chapter.name)
            val page = chapter.pages.single()
            assertEquals("許.jpg", page.name)
            val location = checkNotNull(ArchiveLocation.fromPageId(page.id))
            assertArrayEquals(payload, zip.getInputStream(zip.pageEntry(location, page)).use { it.readBytes() })
        }
    }

    @Test
    fun fallsBackToTheCentralNameForStaleOrMalformedUnicodePaths() {
        val stale = ZipArchiveEntry("1.jpg").apply {
            addExtraField(UnicodePathExtraField("过期.jpg", "before.jpg".toByteArray()))
        }
        val malformed = ZipArchiveEntry("2.jpg").apply {
            addExtraField(unicodePath(name).apply { unicodeName = byteArrayOf(0xc3.toByte(), 0x28) })
        }
        val plain = ZipArchiveEntry("第1话/3.jpg")
        val bytes = zipWithNames(gbk, stale to byteArrayOf(1), malformed to byteArrayOf(2), plain to byteArrayOf(3))

        openCentralDirectory(SeekableInMemoryByteChannel(bytes)).use { zip ->
            val names = zip.entries.asSequence().map { it.displayPath() }.toList()
            assertEquals(listOf("1.jpg", "2.jpg", "??1??/3.jpg"), names)
        }
    }

    @Test
    fun utf8FlagTakesPrecedenceOverAConflictingUnicodeField() {
        val entry = ZipArchiveEntry("正常/1.jpg").apply {
            addExtraField(UnicodePathExtraField("其他/1.jpg", name.toByteArray()))
        }
        val bytes = zipWithNames(Charsets.UTF_8, entry to byteArrayOf(1))

        openCentralDirectory(SeekableInMemoryByteChannel(bytes)).use { zip ->
            val parsed = zip.entries.nextElement()
            assertTrue(parsed.generalPurposeBit.usesUTF8ForNames())
            assertEquals(entry.name, parsed.displayPath())
        }
    }
}

internal val gbk: Charset = Charset.forName("GBK")

internal fun unicodePath(path: String): UnicodePathExtraField = UnicodePathExtraField(path, path.toByteArray(gbk))

internal fun zipWithNames(encoding: Charset, vararg entries: Pair<ZipArchiveEntry, ByteArray>): ByteArray =
    ByteArrayOutputStream().also { bytes ->
        ZipArchiveOutputStream(bytes).use { zip ->
            zip.setEncoding(encoding.name())
            for ((entry, payload) in entries) {
                entry.method = ZipEntry.STORED
                entry.size = payload.size.toLong()
                entry.crc = CRC32().apply { update(payload) }.value
                zip.putArchiveEntry(entry)
                zip.write(payload)
                zip.closeArchiveEntry()
            }
        }
    }.toByteArray()
