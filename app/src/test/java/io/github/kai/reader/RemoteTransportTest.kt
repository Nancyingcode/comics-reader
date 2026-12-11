package io.github.kai.reader

import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Credentials
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteTransportTest {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun onlineImageUsesMemoryAndKeepsTheRequestedVersion() = runBlocking {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/pictures/42.png"))
        val expected = RemoteVersion(etag = "\"image-1\"", length = 10L)
        val transport = RemoteTransport(OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals(expected.etag, chain.request().header("If-Match"))
            chain.response(200, "manga page".toResponseBody(), headers = mapOf("ETag" to checkNotNull(expected.etag)))
        }.build(), RemoteSpaceAllocator { _, _ -> error("Online pages must not allocate a file") })

        val (bytes, actual) = transport.readImage(source, null, expected) {}

        assertEquals("manga page", bytes.decodeToString())
        assertTrue(expected.matches(actual))
    }

    @Test
    fun directoryUsesDepthOneAndAcceptsOnlyDirectChildren() = runBlocking {
        val root = webDavRoot("https://dav.example/library/", "漫画")
        val source = RemoteLocation(root, "account")
        val account = RemoteAccount(root, "reader", "local-password")
        lateinit var request: Request
        val transport = fakeTransport { chain ->
            request = chain.request()
            chain.response(207, davResponse(
                davFile("/library/漫画/10.jpeg", "<D:getetag>&quot;ten&quot;</D:getetag>"),
                davFile("/library/漫画/2.jpeg", "<D:getcontentlength>7</D:getcontentlength>"),
                davFile("/library/漫画/三/", "<D:resourcetype><D:collection/></D:resourcetype>"),
                davFile("/library/漫画/", "<D:resourcetype><D:collection/></D:resourcetype>"),
                davFile("/library/漫画/三/11.jpeg"),
                davFile("/library/漫画2/outside.jpeg"),
                davFile("/library/漫画/..%2Foutside.jpeg"),
                davFile("https://other.example/library/漫画/8.jpeg"),
                davFile("/library/漫画/.ignored/"),
            ).toResponseBody())
        }

        val children = transport.list(source, account)

        assertEquals("PROPFIND", request.method)
        assertEquals("1", request.header("Depth"))
        assertEquals(Credentials.basic("reader", "local-password"), request.header("Authorization"))
        assertEquals(listOf("2.jpeg", "10.jpeg", "三"), children.map(RemoteDavEntry::name))
        assertEquals(7L, children.first().version?.length)
        assertEquals("\"ten\"", children[1].version?.etag)
        assertTrue(children.last().isDirectory)
        assertEquals(children.last().location, RemoteLocation.fromId(children.last().location.id))
    }

    @Test
    fun davRejectsDocumentsWithDoctype() {
        val root = webDavRoot("https://dav.example/", "")
        val account = RemoteAccount(root, "", "")
        val xml = "<!DOCTYPE multistatus><D:multistatus xmlns:D=\"DAV:\"/>"
        assertThrows(IOException::class.java) {
            parseDavListing(xml.byteInputStream(), RemoteLocation(root, "account"), account)
        }
    }

    @Test
    fun allowsExplicitHttpDavButRejectsItForDirectArchives() = runBlocking {
        val root = webDavRoot("http://dav.example/", "comics")
        val account = RemoteAccount(root, "", "")
        val source = RemoteLocation(root, "account")
        val transport = fakeTransport { chain ->
            assertEquals("http", chain.request().url.scheme)
            chain.response(207, davResponse().toResponseBody())
        }
        assertTrue(transport.list(source, account).isEmpty())
        assertEquals(source, RemoteLocation.fromId(source.id))
        assertThrows(IOException::class.java) { parseRemoteUrl("http://dav.example/archive.cbz") }
        assertEquals("t", parseRemoteUrl("https://dav.example/archive.cbz?token=t").queryParameter("token"))
    }

    @Test
    fun davNeverSendsCredentialsToAnotherOriginOrDropsToHttp() {
        val root = webDavRoot("https://dav.example/", "comics")
        val account = RemoteAccount(root, "reader", "local-password")
        val source = RemoteLocation(root, "account")
        val redirects = listOf(
            "http://dav.example/comics/new/",
            "https://other.example/comics/new/",
            "https://dav.example/other/comics/new/",
        )
        for (destination in redirects) {
            val requests = CopyOnWriteArrayList<Request>()
            val transport = fakeTransport { chain ->
                requests.add(chain.request())
                chain.response(302, headers = mapOf("Location" to destination))
            }
            assertThrows(IOException::class.java) { runBlocking { transport.list(source, account) } }
            assertEquals(listOf(root), requests.map { it.url })
        }
    }

    @Test
    fun conditionalGetCanReuseCompleteFileWithSameVersion() = runBlocking {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/volume.cbz?token=opaque"))
        val contents = "package bytes"
        val tag = "\"version-1\""
        val progress = CopyOnWriteArrayList<RemoteDownloadProgress>()
        val transport = fakeTransport { chain ->
            assertNull(chain.request().header("Authorization"))
            val conditional = chain.request().header("If-None-Match")
            if (conditional == null) {
                chain.response(200, contents.toResponseBody(), headers = mapOf("ETag" to tag))
            } else {
                assertEquals(tag, conditional)
                chain.response(304)
            }
        }
        val first = directory.newFile()
        val file = transport.download(source, null, first, null, null, progress::add)
        assertEquals(contents, first.readText())
        assertEquals(tag, file?.version?.etag)
        assertEquals(remoteDigest(contents), file?.version?.sha256)
        assertEquals(RemoteDownloadProgress(contents.length.toLong(), contents.length.toLong()), progress.last())

        val second = directory.newFile()
        assertNull(transport.download(source, null, second, file, null) {})
        assertEquals(0L, second.length())
    }

    @Test
    fun preallocatedDownloadChecksActualBytesAndDiscardsShortResponse() {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/volume.cbz"))
        val allocationSizes = CopyOnWriteArrayList<Long>()
        val allocator = RemoteSpaceAllocator { stream, bytes ->
            allocationSizes.add(bytes)
            stream.channel.write(ByteBuffer.wrap(byteArrayOf(0)), bytes - 1)
            stream.channel.position(bytes)
        }
        val transport = RemoteTransport(OkHttpClient.Builder().addInterceptor { chain ->
            val body = object : ResponseBody() {
                private val data = Buffer().writeUtf8("short")
                override fun contentType() = null
                override fun contentLength() = 12L
                override fun source() = data
            }
            chain.response(200, body)
        }.build(), allocator)
        val target = directory.newFile()

        assertThrows(IOException::class.java) { runBlocking { transport.download(source, null, target, null, null) {} } }

        assertEquals(listOf(12L), allocationSizes)
        assertFalse(target.exists())
    }

    @Test
    fun knownLengthDownloadWritesFromStartOfPreallocatedFile() = runBlocking {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/volume.cbz"))
        val contents = "complete file"
        val allocationSizes = CopyOnWriteArrayList<Long>()
        val transport = RemoteTransport(OkHttpClient.Builder().addInterceptor { chain ->
            chain.response(200, contents.toResponseBody())
        }.build(), RemoteSpaceAllocator { stream, bytes ->
            allocationSizes.add(bytes)
            stream.channel.write(ByteBuffer.wrap(byteArrayOf(0)), bytes - 1)
            stream.channel.position(bytes)
        })
        val target = directory.newFile()

        val file = transport.download(source, null, target, null, null) {}

        assertEquals(listOf(contents.length.toLong()), allocationSizes)
        assertEquals(contents, target.readText())
        assertEquals(remoteDigest(contents), file?.version?.sha256)
    }

    @Test
    fun unknownLengthDownloadDoesNotPreallocate() = runBlocking {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/volume.cbz"))
        val allocations = CopyOnWriteArrayList<Long>()
        val transport = RemoteTransport(OkHttpClient.Builder().addInterceptor { chain ->
            val body = object : ResponseBody() {
                private val data = Buffer().writeUtf8("unknown size")
                override fun contentType() = null
                override fun contentLength() = -1L
                override fun source() = data
            }
            chain.response(200, body)
        }.build(), RemoteSpaceAllocator { _, bytes -> allocations.add(bytes) })
        val target = directory.newFile()

        val file = transport.download(source, null, target, null, null) {}

        assertTrue(allocations.isEmpty())
        assertEquals("unknown size", target.readText())
        assertEquals(12L, file?.version?.length)
    }

    @Test
    fun allocationFailureDiscardsTheDownload() {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/volume.cbz"))
        val transport = RemoteTransport(OkHttpClient.Builder().addInterceptor { chain ->
            chain.response(200, "contents".toResponseBody())
        }.build(), RemoteSpaceAllocator { _, _ -> throw IOException("ENOSPC") })
        val target = directory.newFile()

        val failure = assertThrows(IOException::class.java) {
            runBlocking { transport.download(source, null, target, null, null) {} }
        }

        assertTrue(checkNotNull(failure.message).contains("空间不足"))
        assertFalse(target.exists())
    }

    @Test
    fun ambiguousAllocationFailureReportsConfirmedSpaceShortage() {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/volume.cbz"))
        val original = IOException("allocation failed")
        val allocator = RemoteSpaceAllocator { _, bytes ->
            throw classifyRemoteAllocationFailure(original, bytes) { RemoteAllocationSpace(0, 4_600_000_000L) }
        }
        val transport = fakeTransport(allocator) { chain ->
            val body = object : ResponseBody() {
                private val data = Buffer()
                override fun contentType() = null
                override fun contentLength() = 100_000_000_000L
                override fun source() = data
            }
            chain.response(200, body)
        }
        val target = directory.newFile()

        val failure = assertThrows(IOException::class.java) {
            runBlocking { transport.download(source, null, target, null, null) {} }
        }

        assertEquals("可用空间不足，无法下载远程文件。", failure.message)
        assertTrue(generateSequence<Throwable>(failure, Throwable::cause).any { it === original })
        assertFalse(target.exists())
    }

    @Test
    fun missingDownloadDirectoryIsNotReportedAsAFullDisk() {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/volume.cbz"))
        val transport = fakeTransport { chain -> chain.response(200, "contents".toResponseBody()) }
        val target = java.io.File(directory.root, "missing/volume.cbz")

        val failure = assertThrows(IOException::class.java) {
            runBlocking { transport.download(source, null, target, null, null) {} }
        }

        assertEquals("无法写入正在下载的远程文件。", failure.message)
    }

    @Test
    fun downloadReadFailureIsNotMisclassifiedAsAWriteFailure() {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/volume.cbz"))
        val original = IOException("read failed: ENOSPC")
        val transport = fakeTransport { chain ->
            val body = object : ResponseBody() {
                private val data = object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long = throw original
                    override fun timeout() = Timeout.NONE
                    override fun close() = Unit
                }.buffer()
                override fun contentType() = null
                override fun contentLength() = -1L
                override fun source() = data
            }
            chain.response(200, body)
        }
        val target = directory.newFile()

        val failure = assertThrows(RemoteUnavailable::class.java) {
            runBlocking { transport.download(source, null, target, null, null) {} }
        }

        assertTrue(generateSequence<Throwable>(failure, Throwable::cause).any { it === original })
        assertFalse(target.exists())
    }

    @Test
    fun cancellingDuringAllocationWaitsForTheWriterAndDiscardsItsFile() = runBlocking {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/volume.cbz"))
        val allocating = CompletableDeferred<Unit>()
        val releaseAllocation = CountDownLatch(1)
        val transport = RemoteTransport(OkHttpClient.Builder().addInterceptor { chain ->
            chain.response(200, "contents".toResponseBody())
        }.build(), RemoteSpaceAllocator { stream, bytes ->
            stream.channel.write(ByteBuffer.wrap(byteArrayOf(0)), bytes - 1)
            allocating.complete(Unit)
            check(releaseAllocation.await(5, TimeUnit.SECONDS))
        })
        val target = directory.newFile()
        val job = launch { transport.download(source, null, target, null, null) {} }
        try {
            withTimeout(5000) { allocating.await() }
            job.cancel()
            assertTrue(target.exists())
        } finally {
            releaseAllocation.countDown()
        }
        withTimeout(5000) { job.join() }
        assertFalse(target.exists())
    }

    @Test
    fun conflictingDavLengthDisablesConditionalRequestAndRejectsAnUnexpected304() {
        val account = RemoteAccount(webDavRoot("https://dav.example/", "comics"), "", "")
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/comics/volume.cbz"), "account")
        val contents = "old archive"
        val previous = RemoteFileInfo(
            RemoteVersion(etag = "\"old\"", length = contents.length.toLong(), sha256 = remoteDigest(contents)),
            remoteDigest(source.url.toString()),
        )
        val expected = RemoteVersion(length = contents.length.toLong() + 1)
        lateinit var request: Request
        val transport = fakeTransport { chain ->
            request = chain.request()
            chain.response(304)
        }
        val target = directory.newFile()

        assertThrows(IOException::class.java) {
            runBlocking { transport.download(source, account, target, previous, expected) {} }
        }
        assertNull(request.header("If-None-Match"))
        assertNull(request.header("If-Modified-Since"))
        assertFalse(target.exists())
    }

    @Test
    fun changedPageCannotReplaceThePinnedVersion() {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/pictures/42.png"))
        val expected = RemoteVersion(etag = "\"old\"")
        val transport = fakeTransport { chain ->
            assertEquals(expected.etag, chain.request().header("If-Match"))
            chain.response(200, "new image bytes".toResponseBody(), headers = mapOf("ETag" to "\"new\""))
        }
        val target = directory.newFile()
        assertThrows(RemoteContentChanged::class.java) {
            runBlocking { transport.download(source, null, target, null, expected) {} }
        }
        assertFalse(target.exists())
    }

    @Test
    fun webDavRetriesDisconnectedArchiveTailAndPageWithTheSameHeaders() = runBlocking {
        val root = webDavRoot("http://dav.example/", "comics")
        val source = RemoteLocation(checkNotNull(root.resolve("volume.cbz")), "account")
        val account = RemoteAccount(root, "reader", "local-password")
        val requests = CopyOnWriteArrayList<Request>()
        val failedRanges = mutableSetOf<String>()
        val tag = "\"version-1\""
        val transport = fakeTransport { chain ->
            val request = chain.request()
            val range = checkNotNull(request.header("Range"))
            requests.add(request)
            if (failedRanges.add(range)) {
                if (range == "bytes=-2") throw IOException("Unexpected end of stream", EOFException())
                throw SocketException("Connection reset")
            }
            if (range == "bytes=-2") {
                chain.response(206, "45".toResponseBody(), mapOf("ETag" to tag, "Content-Range" to "bytes 4-5/6"))
            } else {
                chain.response(206, "23".toResponseBody(), mapOf("ETag" to tag, "Content-Range" to "bytes 2-3/6"))
            }
        }

        val tail = transport.archiveTail(source, account, 2)
        val page = transport.archiveRange(tail.location, account, 2, 2, tail.version) { it.readRangeBytes(2) }

        assertEquals("45", tail.bytes.decodeToString())
        assertEquals("23", page.decodeToString())
        assertEquals(listOf("bytes=-2", "bytes=-2", "bytes=2-3", "bytes=2-3"), requests.map { it.header("Range") })
        assertEquals(listOf(null, null, tag, tag), requests.map { it.header("If-Range") })
        assertTrue(requests.all { it.header("Authorization") == Credentials.basic("reader", "local-password") })
    }

    @Test
    fun webDavRetriesAnInterruptedRangeAfterDiscardingThePartialFile() = runBlocking {
        val root = webDavRoot("http://dav.example/", "comics")
        val source = RemoteLocation(checkNotNull(root.resolve("volume.cbz")), "account")
        val account = RemoteAccount(root, "", "")
        val tag = "\"version-1\""
        val expected = RemoteVersion(etag = tag, length = 4, rangeUrlKey = remoteDigest(source.url.toString()))
        val target = directory.newFile()
        var requests = 0
        val allocations = CopyOnWriteArrayList<Long>()
        val allocator = RemoteSpaceAllocator { stream, bytes ->
            allocations.add(bytes)
            stream.channel.write(ByteBuffer.wrap(byteArrayOf(0)), bytes - 1)
            stream.channel.position(bytes)
        }
        val transport = fakeTransport(allocator) { chain ->
            val body = if (++requests == 1) {
                object : ResponseBody() {
                    private val partial = object : Source {
                        private var started = false

                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (started) throw SocketException("Connection reset")
                            started = true
                            sink.writeUtf8("ab")
                            return 2
                        }

                        override fun timeout() = Timeout.NONE
                        override fun close() = Unit
                    }.buffer()

                    override fun contentType() = null
                    override fun contentLength() = 4L
                    override fun source() = partial
                }
            } else {
                assertFalse(target.exists())
                "1234".toResponseBody()
            }
            chain.response(206, body, mapOf("ETag" to tag, "Content-Range" to "bytes 0-3/4"))
        }

        transport.archiveRange(source, account, 0, 4, expected, discard = { target.delete() }) { input ->
            target.outputStream().use { stream ->
                stream.allocateRemoteBytes(transport.spaceAllocator, 4)
                input.copyTo(stream)
            }
        }

        assertEquals(2, requests)
        assertEquals(listOf(4L, 4L), allocations)
        assertEquals("1234", target.readText())
    }

    @Test
    fun webDavLimitsRetriesAndRespectsServerWaits() {
        val root = webDavRoot("http://dav.example/", "comics")
        val source = RemoteLocation(checkNotNull(root.resolve("volume.cbz")), "account")
        val account = RemoteAccount(root, "", "")
        var attempts = 0
        val unavailable = fakeTransport {
            attempts++
            throw SocketException("Connection reset")
        }
        assertThrows(RemoteUnavailable::class.java) { runBlocking { unavailable.archiveTail(source, account, 2) } }
        assertEquals(2, attempts)

        var busyAttempts = 0
        val busy = fakeTransport { chain ->
            busyAttempts++
            chain.response(503, headers = mapOf("Retry-After" to "5"))
        }
        assertThrows(RemoteUnavailable::class.java) { runBlocking { busy.archiveTail(source, account, 2) } }
        assertEquals(1, busyAttempts)
    }

    @Test
    fun cancellingDownloadCancelsCallAndRemovesTemporaryFile() = runBlocking {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/volume.zip"))
        val firstRead = CompletableDeferred<Unit>()
        val sourceClosed = CompletableDeferred<Unit>()
        val observedCancellation = CompletableDeferred<Unit>()
        val transport = fakeTransport { chain ->
            val cancellableBody = object : ResponseBody() {
                private val data = object : Source {
                    private var sentFirstChunk = false
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (!sentFirstChunk) {
                            sentFirstChunk = true
                            firstRead.complete(Unit)
                            val size = byteCount.coerceAtMost(4096).toInt()
                            sink.write(ByteArray(size))
                            return size.toLong()
                        }
                        while (!chain.call().isCanceled()) Thread.sleep(10)
                        observedCancellation.complete(Unit)
                        throw InterruptedIOException("cancelled")
                    }

                    override fun timeout(): Timeout = Timeout.NONE
                    override fun close() { sourceClosed.complete(Unit) }
                }.buffer()

                override fun contentType() = null
                override fun contentLength() = -1L
                override fun source(): BufferedSource = data
            }
            chain.response(200, cancellableBody)
        }
        val target = directory.newFile()
        val job = launch { transport.download(source, null, target, null, null) {} }
        withTimeout(5000) {
            firstRead.await()
            job.cancelAndJoin()
            observedCancellation.await()
            sourceClosed.await()
        }
        assertFalse(target.exists())
    }

    @Test
    fun cancellingQueuedDownloadRemovesTemporaryFileBeforeAnyCallback() = runBlocking {
        val dispatcher = okhttp3.Dispatcher().apply { maxRequests = 1 }
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CountDownLatch(1)
        val transport = RemoteTransport(OkHttpClient.Builder().dispatcher(dispatcher).addInterceptor { chain ->
            if (chain.request().url.encodedPath == "/active.zip") {
                firstStarted.complete(Unit)
                check(releaseFirst.await(10, TimeUnit.SECONDS))
            }
            chain.response(200, "archive".toResponseBody())
        }.build())
        val firstSource = RemoteLocation(parseRemoteUrl("https://dav.example/active.zip"))
        val queuedSource = RemoteLocation(parseRemoteUrl("https://dav.example/queued.zip"))
        val firstTarget = directory.newFile()
        val queuedTarget = directory.newFile()
        val first = launch { transport.download(firstSource, null, firstTarget, null, null) {} }
        try {
            withTimeout(5000) { firstStarted.await() }
            val queued = launch(start = CoroutineStart.UNDISPATCHED) {
                transport.download(queuedSource, null, queuedTarget, null, null) {}
            }
            assertEquals(1, dispatcher.queuedCallsCount())
            withTimeout(5000) { queued.cancelAndJoin() }
            assertFalse(queuedTarget.exists())
        } finally {
            releaseFirst.countDown()
        }
        first.join()
        assertEquals("archive", firstTarget.readText())
    }

    @Test
    fun cancellingAfterBodyBeforeDeliveryDiscardsCompleteTemporaryFile() = runBlocking {
        val source = RemoteLocation(parseRemoteUrl("https://dav.example/volume.zip"))
        val releaseBody = CountDownLatch(1)
        val deliveries = LinkedBlockingQueue<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                deliveries.add(block)
            }
        }
        val transport = fakeTransport { chain ->
            check(releaseBody.await(5, TimeUnit.SECONDS))
            chain.response(200, "complete archive".toResponseBody())
        }
        val target = directory.newFile()
        val job = launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
            transport.download(source, null, target, null, null) {}
        }
        releaseBody.countDown()
        val deliverResponse = deliveries.poll(5, TimeUnit.SECONDS)
        try {
            assertEquals("complete archive", target.readText())
        } finally {
            job.cancel()
            deliverResponse?.run()
            while (!job.isCompleted) {
                checkNotNull(deliveries.poll(5, TimeUnit.SECONDS)) { "Cancelled download did not finish" }.run()
            }
        }
        assertFalse(target.exists())
    }

    private fun fakeTransport(
        allocator: RemoteSpaceAllocator = noRemoteSpaceAllocation,
        simulate: (Interceptor.Chain) -> Response,
    ): RemoteTransport = RemoteTransport(OkHttpClient.Builder().addInterceptor(simulate).build(), allocator)

    private fun Interceptor.Chain.response(
        status: Int,
        body: ResponseBody = "".toResponseBody(),
        headers: Map<String, String> = emptyMap(),
    ): Response = Response.Builder().request(request()).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
        .body(body).apply { headers.forEach { (name, value) -> header(name, value) } }.build()

    private fun davResponse(vararg entries: String): String =
        "<D:multistatus xmlns:D=\"DAV:\">${entries.joinToString("")}</D:multistatus>"

    private fun davFile(href: String, properties: String = ""): String = """<D:response><D:href>$href</D:href>
        <D:propstat><D:prop>$properties</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"""
}
