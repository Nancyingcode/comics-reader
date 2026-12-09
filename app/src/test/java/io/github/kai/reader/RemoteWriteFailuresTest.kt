package io.github.kai.reader

import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteWriteFailuresTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun `only explicit capacity and quota errors indicate insufficient space`() {
        assertTrue(IOException("write failed: ENOSPC (No space left on device)").isRemoteDiskFull())
        assertTrue(IOException("outer", IOException("write failed: EDQUOT (Disk quota exceeded)")).isRemoteDiskFull())
        assertTrue(IOException("enospc").isRemoteDiskFull())
        assertFalse(IOException("open failed: EACCES (Permission denied)").isRemoteDiskFull())
        assertFalse(IOException("/missing/ENOSPC/file: open failed: ENOENT").isRemoteDiskFull())
    }

    @Test
    fun `cyclic causes do not hang capacity classification`() {
        val first = IOException("first")
        val second = IOException("second", first)
        first.initCause(second)

        assertFalse(first.isRemoteDiskFull())
    }

    @Test
    fun `output failures retain their cause and use the appropriate write message`() {
        val diskFailure = IOException("outer", IOException("write failed: EDQUOT (Disk quota exceeded)"))
        val output = object : OutputStream() {
            override fun write(value: Int) { throw diskFailure }
        }
        val writes = RemoteWriteFailures("空间不足", "写入失败")

        val wrapped = assertThrows(IOException::class.java) { writes.protect(output).write(1) }

        assertEquals("空间不足", wrapped.message)
        assertSame(diskFailure, wrapped.cause)

        val unavailable = IOException("device unavailable")
        val other = assertThrows(IOException::class.java) { writes.handle { throw unavailable } }
        assertEquals("写入失败", other.message)
        assertSame(unavailable, other.cause)
    }

    @Test
    fun `allocation shortage uses remaining bytes and retains the original failure`() {
        val original = IOException("allocation failed")
        val insufficient = classifyRemoteAllocationFailure(original, 100L) { RemoteAllocationSpace(70L, 29L) }

        assertTrue(insufficient is RemoteInsufficientSpace)
        assertSame(original, insufficient.cause)
        assertTrue(insufficient.isRemoteDiskFull())

        val enough = classifyRemoteAllocationFailure(original, 100L) { RemoteAllocationSpace(70L, 30L) }
        assertSame(original, enough)
    }

    @Test
    fun `failed or invalid capacity queries preserve allocation errors`() {
        val original = IOException("allocation failed")
        val ioFailure = classifyRemoteAllocationFailure(original, 100L) { throw IOException("query failed") }
        val securityFailure = classifyRemoteAllocationFailure(original, 100L) { throw SecurityException("query denied") }
        val invalid = classifyRemoteAllocationFailure(original, 100L) { RemoteAllocationSpace(-1L, 0L) }

        assertSame(original, ioFailure)
        assertSame(original, securityFailure)
        assertSame(original, invalid)

        assertThrows(java.util.concurrent.CancellationException::class.java) {
            classifyRemoteAllocationFailure(original, 100L) { throw java.util.concurrent.CancellationException() }
        }
    }

    @Test
    fun `offline allocation quota failure retains its cause`() {
        val source = directory.newFile().apply { writeText("cached image") }
        val destination = directory.newFile()
        val lease = lease(source, "cached image")
        val original = IOException("allocation failed", IOException("write failed: EDQUOT (Disk quota exceeded)"))
        val allocator = RemoteSpaceAllocator { _, _ -> throw original }

        val failure = lease.use {
            assertThrows(IOException::class.java) { copyVerified(it, destination, allocator) {} }
        }

        assertEquals("可用空间不足，无法保存离线章节。", failure.message)
        assertSame(original, failure.cause)
    }

    @Test
    fun `a missing source or destination directory is not reported as a full disk`() {
        val source = directory.newFile().apply { writeText("cached image") }
        val missingDirectory = File(directory.root, "missing")
        val destination = File(missingDirectory, "image")

        lease(source, "cached image").use { lease ->
            val failure = assertThrows(FileNotFoundException::class.java) {
                copyVerified(lease, destination, noRemoteSpaceAllocation) {}
            }
            assertFalse(checkNotNull(failure.message).contains("空间不足"))
        }

        val missingSource = File(missingDirectory, "ENOSPC")
        val unusedDestination = directory.newFile()
        lease(missingSource, "cached image").use { lease ->
            val failure = assertThrows(FileNotFoundException::class.java) {
                copyVerified(lease, unusedDestination, noRemoteSpaceAllocation) {}
            }
            assertFalse(checkNotNull(failure.message).contains("空间不足"))
        }
    }

    private fun lease(file: File, contents: String): RemoteFileLease {
        val version = RemoteVersion(length = contents.length.toLong(), sha256 = remoteDigest(contents))
        return RemoteFileLease(file, RemoteFileInfo(version, remoteDigest("url")), Closeable {})
    }
}
