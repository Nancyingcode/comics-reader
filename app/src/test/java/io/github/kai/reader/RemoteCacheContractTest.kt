package io.github.kai.reader

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteCacheContractTest {
    @get:Rule val temporary = TemporaryFolder()

    private val ordinary get() = File(temporary.root, "ordinary")
    private val offline get() = File(temporary.root, "offline")

    @Test
    fun `clearing ordinary cache keeps the open edition until readers release it`() {
        val store = RemoteContentStore(ordinary, offline)
        val location = RemoteLocation(parseRemoteUrl("https://reader.example/book.cbz"))
        val contents = "downloaded book"
        val version = RemoteVersion(length = contents.length.toLong(), sha256 = remoteDigest(contents))
        val info = RemoteFileInfo(version, remoteDigest(location.url.toString()))
        val part = store.createPart().apply { writeText(contents) }
        val first = store.cache(RemoteFileKind.ARCHIVE, location, part, info)
        val backingFile = first.file

        first.use {
            checkNotNull(store.cached(RemoteFileKind.ARCHIVE, location)).use { second ->
                store.clearCache()

                assertNull(store.cached(RemoteFileKind.ARCHIVE, location))
                assertNull(store.cached(RemoteFileKind.ARCHIVE, location, version))
                assertEquals(contents, second.file.readText())
            }
            assertEquals(contents, backingFile.readText())
        }
        assertFalse(backingFile.exists())
    }

    @Test
    fun `a cache entry removed by the system is a miss and can be stored again`() {
        val store = RemoteContentStore(ordinary, offline)
        val location = RemoteLocation(parseRemoteUrl("https://reader.example/book.cbz"))
        val contents = "downloaded book"
        val info = RemoteFileInfo(
            RemoteVersion(length = contents.length.toLong(), sha256 = remoteDigest(contents)),
            remoteDigest(location.url.toString()),
        )
        val first = store.createPart().apply { writeText(contents) }
        val cachedFile = store.cache(RemoteFileKind.ARCHIVE, location, first, info).use { it.file }
        assertTrue(cachedFile.delete())

        assertNull(store.cached(RemoteFileKind.ARCHIVE, location))

        val replacement = store.createPart().apply { writeText(contents) }
        store.cache(RemoteFileKind.ARCHIVE, location, replacement, info).use { lease ->
            assertEquals(contents, lease.file.readText())
        }
    }

    @Test
    fun `offline deletion removes chapter availability and keeps an open copy usable`() {
        val store = RemoteContentStore(ordinary, offline)
        val (part, chapter) = stageImageChapter(store, "edition-a", "saved image")
        store.publishOffline(part, chapter, archive = null)
        val reader = checkNotNull(store.offlineChapter(chapter.id))
        val backingFile = checkNotNull(reader.chapter.pages.single().remoteFile)

        reader.use {
            assertEquals(reader.directory.listFiles().orEmpty().sumOf(File::length) +
                File(reader.directory.parentFile, "latest").length(), store.offlineSize(chapter.id))
            store.clearCache()
            checkNotNull(store.offlineChapter(chapter.id)).close()
            assertEquals("saved image", backingFile.readText())

            store.deleteOffline(chapter.id)
            assertNull(store.offlineSize(chapter.id))
            assertNull(store.offlineChapter(chapter.id))
            assertEquals("saved image", backingFile.readText())
        }
        assertFalse(backingFile.exists())
    }

    @Test
    fun `a detail preview leases only the matching page of the requested snapshot`() {
        val store = RemoteContentStore(ordinary, offline)
        val (part, chapter) = stageImageChapter(store, "edition-a", "saved image")
        store.publishOffline(part, chapter, archive = null)
        val page = chapter.pages.single()

        assertTrue(store.hasOfflineSnapshot(chapter.id))
        assertNull(store.offlineImage("different-chapter", page))
        assertNull(store.offlineImage(chapter.id, page.copy(remoteVersion = RemoteVersion(etag = "\"other\"").encode())))
        val preview = checkNotNull(store.offlineImage(chapter.id, page))
        val file = checkNotNull(preview.page.remoteFile)
        preview.use {
            store.deleteOffline(chapter.id)
            assertFalse(store.hasOfflineSnapshot(chapter.id))
            assertEquals("saved image", file.readText())
        }
        assertFalse(file.exists())
    }

    @Test
    fun `an incomplete replacement keeps the previous offline chapter published`() {
        val store = RemoteContentStore(ordinary, offline)
        val (complete, original) = stageImageChapter(store, "edition-a", "original image")
        store.publishOffline(complete, original, archive = null)

        val (truncated, replacement) = stageImageChapter(store, "edition-b", "short", expectedBytes = 100)
        assertThrows(IOException::class.java) { store.publishOffline(truncated, replacement, archive = null) }

        checkNotNull(store.offlineChapter(original.id)).use { saved ->
            assertEquals("edition-a", saved.chapter.sourceVersion)
            assertEquals("original image", saved.chapter.pages.single().remoteFile?.readText())
        }
    }

    @Test
    fun `a preallocated short offline copy cannot replace the published chapter`() {
        val store = RemoteContentStore(ordinary, offline)
        val (complete, original) = stageImageChapter(store, "edition-a", "original image")
        store.publishOffline(complete, original, archive = null)
        val pending = store.createOfflinePart()
        val source = temporary.newFile().apply { writeText("short") }
        val destination = File(pending, RemoteContentStore.offlineImageName(0))
        val info = RemoteFileInfo(RemoteVersion(length = 32, sha256 = remoteDigest("short")), remoteDigest("url"))
        val lease = RemoteFileLease(source, info, Closeable {})
        val allocator = RemoteSpaceAllocator { stream, bytes ->
            stream.channel.write(ByteBuffer.wrap(byteArrayOf(0)), bytes - 1)
            stream.channel.position(bytes)
        }

        lease.use {
            assertThrows(IOException::class.java) { copyVerified(it, destination, allocator) {} }
        }

        assertEquals(32L, destination.length())
        checkNotNull(store.offlineChapter(original.id)).use { saved ->
            assertEquals("edition-a", saved.chapter.sourceVersion)
            assertEquals("original image", saved.chapter.pages.single().remoteFile?.readText())
        }
    }

    @Test
    fun `a cancelled preallocated offline copy keeps the published chapter`() {
        val store = RemoteContentStore(ordinary, offline)
        val (complete, original) = stageImageChapter(store, "edition-a", "original image")
        store.publishOffline(complete, original, archive = null)
        val pending = store.createOfflinePart()
        val source = temporary.newFile().apply { writeText("replacement") }
        val destination = File(pending, RemoteContentStore.offlineImageName(0))
        val info = RemoteFileInfo(RemoteVersion(length = source.length(), sha256 = remoteDigest("replacement")), remoteDigest("url"))
        val lease = RemoteFileLease(source, info, Closeable {})
        var cancelled = false
        val allocator = RemoteSpaceAllocator { stream, bytes ->
            stream.channel.write(ByteBuffer.wrap(byteArrayOf(0)), bytes - 1)
            cancelled = true
        }

        lease.use {
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                copyVerified(it, destination, allocator) {
                    if (cancelled) throw java.util.concurrent.CancellationException("cancelled")
                }
            }
        }

        checkNotNull(store.offlineChapter(original.id)).use { saved ->
            assertEquals("edition-a", saved.chapter.sourceVersion)
            assertEquals("original image", saved.chapter.pages.single().remoteFile?.readText())
        }
    }

    @Test
    fun `offline copy keeps reading an open cache source unlinked during allocation`() {
        val source = temporary.newFile().apply { writeText("cached image") }
        val destination = temporary.newFile()
        val info = RemoteFileInfo(RemoteVersion(length = source.length(), sha256 = remoteDigest("cached image")), remoteDigest("url"))
        val lease = RemoteFileLease(source, info, Closeable {})
        val allocator = RemoteSpaceAllocator { stream, bytes ->
            // Windows may prevent deleting an open file; Android uses unlink semantics.
            assumeTrue(source.delete())
            stream.channel.write(ByteBuffer.wrap(byteArrayOf(0)), bytes - 1)
        }

        lease.use { copyVerified(it, destination, allocator) {} }

        assertEquals("cached image", destination.readText())
    }

    @Test
    fun `a newly saved edition is visible without changing the active offline copy`() {
        val store = RemoteContentStore(ordinary, offline)
        val (complete, original) = stageImageChapter(store, "edition-a", "original image")
        store.publishOffline(complete, original, archive = null)
        val reader = checkNotNull(store.offlineChapter(original.id))
        val backingFile = checkNotNull(reader.chapter.pages.single().remoteFile)

        reader.use {
            val (newPart, replacement) = stageImageChapter(store, "edition-b", "replacement image")
            store.publishOffline(newPart, replacement, archive = null)

            checkNotNull(store.offlineChapter(original.id)).use { newReader ->
                assertEquals("edition-b", newReader.chapter.sourceVersion)
                assertEquals("replacement image", newReader.chapter.pages.single().remoteFile?.readText())
            }
            assertTrue(backingFile.isFile)
            assertEquals("original image", backingFile.readText())
        }
        assertFalse(backingFile.exists())
    }

    @Test
    fun `recreating the store preserves active staging and the published chapter`() {
        val store = RemoteContentStore(ordinary, offline)
        val (complete, original) = stageImageChapter(store, "edition-a", "saved image")
        store.publishOffline(complete, original, archive = null)
        val pendingDownload = store.createPart().apply { writeText("interrupted download") }
        assertEquals(File(offline, "downloads").canonicalFile, checkNotNull(pendingDownload.parentFile).canonicalFile)
        val (pendingOffline, _) = stageImageChapter(store, "edition-b", "interrupted save")
        val abandonedSnapshot = File(offline, "${remoteDigest(original.id)}/snapshot-${UUID.randomUUID()}")
        assertTrue(abandonedSnapshot.mkdir())
        File(abandonedSnapshot, RemoteContentStore.offlineImageName(0)).writeText("unpublished image")

        val reopened = RemoteContentStore(ordinary, offline)

        assertTrue(pendingDownload.exists())
        assertTrue(pendingOffline.exists())
        assertFalse(abandonedSnapshot.exists())
        checkNotNull(reopened.offlineChapter(original.id)).use { saved ->
            assertEquals("edition-a", saved.chapter.sourceVersion)
            assertEquals("saved image", saved.chapter.pages.single().remoteFile?.readText())
        }
    }

    @Test
    fun `first initialization removes only abandoned downloads from old and new staging directories`() {
        val legacy = File(ordinary, "incoming").apply { mkdirs() }
        val staging = File(offline, "downloads").apply { mkdirs() }
        val saves = File(offline, "incoming").apply { mkdirs() }
        val oldPart = File(legacy, "download-old.part").apply { writeText("old") }
        val newPart = File(staging, "download-new.part").apply { writeText("new") }
        val oldSave = File(saves, "save-old").apply { mkdir() }
        val unrelatedLegacy = File(legacy, "unrelated.txt").apply { writeText("keep") }
        val unrelatedStaging = File(staging, "unrelated.txt").apply { writeText("keep") }
        val unrelatedSave = File(saves, "unrelated").apply { mkdir() }

        RemoteContentStore(ordinary, offline)

        assertFalse(oldPart.exists())
        assertFalse(newPart.exists())
        assertFalse(oldSave.exists())
        assertTrue(unrelatedLegacy.exists())
        assertTrue(unrelatedStaging.exists())
        assertTrue(unrelatedSave.exists())
    }

    private fun stageImageChapter(
        store: RemoteContentStore,
        edition: String,
        contents: String,
        expectedBytes: Long = contents.length.toLong(),
    ): Pair<File, LocalChapter> {
        val part = store.createOfflinePart()
        File(part, RemoteContentStore.offlineImageName(0)).writeText(contents)
        val version = RemoteVersion(length = expectedBytes, sha256 = remoteDigest(contents)).encode()
        val page = ReaderPage("page", "001.jpg", 960, 1255, remoteVersion = version)
        return part to LocalChapter("chapter", "Chapter", listOf(page), edition)
    }
}
