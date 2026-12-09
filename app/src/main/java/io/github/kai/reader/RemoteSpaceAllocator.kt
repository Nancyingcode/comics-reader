package io.github.kai.reader

import android.os.Build
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException

internal fun interface RemoteSpaceAllocator {
    fun allocate(stream: FileOutputStream, bytes: Long)
}

internal val noRemoteSpaceAllocation = RemoteSpaceAllocator { _, _ -> }

internal class AndroidRemoteSpaceAllocator(
    private val storage: StorageManager,
    private val internalDirectory: File,
) : RemoteSpaceAllocator {
    override fun allocate(stream: FileOutputStream, bytes: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && !storage.isAllocationSupported(stream.fd)) return
        try {
            storage.allocateBytes(stream.fd, bytes)
        } catch (failure: IOException) {
            val errno = generateSequence<Throwable>(failure, Throwable::cause)
                .filterIsInstance<ErrnoException>().firstOrNull()?.errno
            val unsupported = errno == OsConstants.ENOSYS || errno == OsConstants.ENOTSUP || errno == OsConstants.EOPNOTSUPP
            if (unsupported) {
                // Older Android versions cannot query support; fall back only for an explicit unsupported errno.
                stream.channel.truncate(0)
                return
            }
            if (errno != null || failure is FileNotFoundException || failure.isRemoteDiskFull()) throw failure
            throw classifyRemoteAllocationFailure(failure, bytes) {
                // 预分配失败后文件可能已占用部分块，只需比较尚未分配的空间。
                val allocated = Math.multiplyExact(Os.fstat(stream.fd).st_blocks, 512L)
                val volume = storage.getUuidForPath(internalDirectory)
                RemoteAllocationSpace(allocated, storage.getAllocatableBytes(volume))
            }
        }
    }
}

internal class RemoteInsufficientSpace(cause: IOException) : IOException(cause)

internal data class RemoteAllocationSpace(val allocatedBytes: Long, val allocatableBytes: Long)

internal fun classifyRemoteAllocationFailure(
    failure: IOException,
    requestedBytes: Long,
    querySpace: () -> RemoteAllocationSpace,
): IOException = try {
    val space = querySpace()
    val hasReliableCapacity = space.allocatedBytes >= 0 && space.allocatableBytes >= 0
    if (!hasReliableCapacity) failure else {
        val needed = (requestedBytes - space.allocatedBytes).coerceAtLeast(0)
        if (needed > space.allocatableBytes) RemoteInsufficientSpace(failure) else failure
    }
} catch (_: IOException) {
    failure
} catch (_: ErrnoException) {
    failure
} catch (queryFailure: RuntimeException) {
    if (queryFailure is CancellationException) throw queryFailure
    failure
}

internal fun FileOutputStream.allocateRemoteBytes(allocator: RemoteSpaceAllocator, bytes: Long?) {
    if (bytes == null || bytes <= 0) return
    allocator.allocate(this, bytes)
    channel.position(0)
}
