package io.github.kai.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import coil3.disk.DiskCache
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.Path.Companion.toOkioPath

internal class PageThumbnailCache(directory: File) {
    private val disk by lazy {
        DiskCache.Builder().directory(directory.toOkioPath()).maxSizeBytes(48L * 1024 * 1024).build()
    }
    private val readers = Dispatchers.IO.limitedParallelism(4)
    private val writer = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val pendingWrites = Semaphore(16)
    private val changes = Mutex()
    private val revision = AtomicLong()
    val generation: Long get() = revision.get()

    suspend fun read(key: String): Bitmap? = readOn(readers, { it?.recycle() }) {
        try {
            disk.openSnapshot(key)?.use { BitmapFactory.decodeFile(it.data.toString()) }
        } catch (_: IOException) {
            null
        }
    }

    fun remember(key: String, bitmap: Bitmap, generation: Long) {
        if (!pendingWrites.tryAcquire()) return
        writer.launch {
            try {
                changes.withLock {
                    // Compression stays off the display path, and work queued before a clear must not refill the cache.
                    if (generation == revision.get()) write(key, bitmap)
                }
            } catch (_: IOException) {
                // A full or unavailable cache directory must not prevent the preview from being displayed.
            } finally {
                pendingWrites.release()
            }
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        changes.withLock {
            revision.incrementAndGet()
            disk.clear()
        }
    }

    private fun write(key: String, bitmap: Bitmap) {
        val editor = disk.openEditor(key) ?: return
        var committed = false
        try {
            val encoded = File(editor.data.toString()).outputStream().buffered().use { output ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            }
            if (encoded) {
                File(editor.metadata.toString()).outputStream().close()
                editor.commit()
                committed = true
            }
        } finally {
            if (!committed) editor.abort()
        }
    }
}
