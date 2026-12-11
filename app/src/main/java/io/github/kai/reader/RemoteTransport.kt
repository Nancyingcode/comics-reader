package io.github.kai.reader

import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

data class RemoteDownloadProgress(val downloadedBytes: Long, val totalBytes: Long?, val isByteProgress: Boolean = true)

internal data class RemoteLocation(val url: HttpUrl, val accountId: String? = null) {
    val id: String get() = "$PREFIX${accountId.orEmpty()}:${url.toString().encodeRemoteField()}"
    val displayPath: String get() = url.pathSegments.joinToString("/", prefix = "/")
    val displayName: String get() = url.pathSegments.lastOrNull { it.isNotEmpty() } ?: url.host
    val isWebDav: Boolean get() = accountId != null

    companion object {
        private const val PREFIX = "kai-remote:"

        fun fromId(id: String): RemoteLocation? {
            if (!id.startsWith(PREFIX)) return null
            val parts = id.removePrefix(PREFIX).split(':', limit = 2)
            if (parts.size != 2) return null
            return try {
                val account = parts[0].ifEmpty { null }
                val url = parts[1].decodeRemoteField().toHttpUrlOrNull()?.takeIf { it.canRead(allowHttp = account != null) }
                    ?: return null
                RemoteLocation(url, account)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

internal data class RemoteDavEntry(
    val location: RemoteLocation,
    val name: String,
    val isDirectory: Boolean,
    val mimeType: String? = null,
    val version: RemoteVersion? = null,
) {
    val isArchive: Boolean get() = !isDirectory && location.displayName.isComicArchive()
    val isImage: Boolean get() = !isDirectory && isImageFile(location.displayName, mimeType)
}

internal data class RemoteAccount(val root: HttpUrl, val username: String, val password: String) {
    fun permits(url: HttpUrl): Boolean = url.canRead(allowHttp = true) && url.isSameOrigin(root) &&
        url.query == null && url.safePath() && url.folderSegments().startsWithSegments(root.folderSegments())
}

internal data class RemoteVersion(
    val etag: String? = null,
    val modified: String? = null,
    val length: Long? = null,
    val sha256: String? = null,
    val rangeUrlKey: String? = null,
) {
    val hasValidator: Boolean get() = etag != null || modified != null
    val canMatch: Boolean get() = hasValidator || sha256 != null

    fun encode(): String = (listOf(etag, modified, length?.toString(), sha256) + listOfNotNull(rangeUrlKey))
        .joinToString(":") { it.orEmpty().encodeRemoteField() }

    fun matches(actual: RemoteVersion): Boolean {
        if (rangeUrlKey != null && rangeUrlKey != actual.rangeUrlKey) return false
        if (sha256 != null) return sha256 == actual.sha256
        if (etag != null) return etag == actual.etag && (length == null || length == actual.length)
        return modified != null && modified == actual.modified && (length == null || length == actual.length)
    }

    fun changed(result: RemoteVersion): Boolean {
        if (rangeUrlKey != null && result.rangeUrlKey != null && rangeUrlKey != result.rangeUrlKey) return true
        if (sha256 != null && result.sha256 != null && sha256 != result.sha256) return true
        if (etag != null && result.etag != null && etag != result.etag) return true
        if (length != null && result.length != null && length != result.length) return true
        return etag == null && modified != null && result.modified != null && modified != result.modified
    }

    companion object {
        fun decode(value: String?): RemoteVersion? {
            if (value == null) return null
            val parts = value.split(':')
            if (parts.size !in 4..5) return null
            return try {
                val fields = parts.map { it.decodeRemoteField().ifEmpty { null } }
                val (etag, date, length, hash) = fields
                val urlKey = fields.getOrNull(4)
                if (parts.size == 5 && urlKey?.isRemoteDigest() != true) return null
                RemoteVersion(etag, date, length?.toLongOrNull(), hash, urlKey)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

internal data class RemoteFileInfo(val version: RemoteVersion, val effectiveUrlKey: String) {
    fun matches(expected: RemoteVersion): Boolean = expected.matches(version.copy(rangeUrlKey = effectiveUrlKey))
}

internal class RemoteUnavailable(
    cause: IOException? = null,
    val canRetry: Boolean = false,
) : IOException("无法连接远程来源，请检查网络后重试。", cause)

internal class RemoteContentChanged : IOException("远程内容已更改，请重新打开章节。")

internal class RemoteMissing(message: String) : IOException(message)

internal class RemoteRangeUnsupported : IOException("服务器未提供可验证的分段响应。")

internal data class RemoteArchiveTail(
    val location: RemoteLocation,
    val version: RemoteVersion,
    val start: Long,
    val bytes: ByteArray,
)

internal class RemoteTransport(
    client: OkHttpClient = OkHttpClient(),
    internal val spaceAllocator: RemoteSpaceAllocator = noRemoteSpaceAllocation,
) {
    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    suspend fun list(folder: RemoteLocation, account: RemoteAccount): List<RemoteDavEntry> =
        read(folder, account, { url ->
            Request.Builder().url(url)
                .header("Depth", "1")
                .method("PROPFIND", propfind.toRequestBody("application/xml; charset=utf-8".toMediaType()))
        }) { response ->
            if (response.code != 207) {
                response.checkStatus()
                throw IOException("服务器未提供有效的 WebDAV 目录列表。")
            }
            response.body.byteStream().use { parseDavListing(it, folder.copy(url = response.request.url), account) }
        }

    suspend fun archiveTail(
        location: RemoteLocation,
        account: RemoteAccount?,
        count: Int,
        expected: RemoteVersion? = null,
    ): RemoteArchiveTail = readRange(location, account, RequestedRange(null, count), expected) { response, range, version, input ->
        RemoteArchiveTail(location.copy(url = response.request.url), version, range.first, input.readRangeBytes(range.count.toInt()))
    }

    suspend fun <T> archiveRange(
        location: RemoteLocation,
        account: RemoteAccount?,
        first: Long,
        count: Int,
        expected: RemoteVersion,
        discard: (() -> Unit)? = null,
        consume: (InputStream) -> T,
    ): T = readRange(location, account, RequestedRange(first, count), expected, discard) { _, _, _, input -> consume(input) }

    private suspend fun <T> readRange(
        location: RemoteLocation,
        account: RemoteAccount?,
        requested: RequestedRange,
        expected: RemoteVersion?,
        discard: (() -> Unit)? = null,
        consume: (Response, AcceptedRange, RemoteVersion, InputStream) -> T,
    ): T {
        val context = currentCoroutineContext()
        return read(location, account, { url ->
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity").header("Range", requested.header)
            if (expected == null) request.header("Cache-Control", "no-cache")
            else if (expected.rangeUrlKey == remoteDigest(url.toString())) {
                request.header("If-Range", checkNotNull(expected.etag))
            }
            request
        }, discard) { response ->
            val effectiveUrlKey = remoteDigest(response.request.url.toString())
            val etag = response.headers.values("ETag").singleOrNull().asStrongEntityTag()
            if (expected != null) {
                if (effectiveUrlKey != expected.rangeUrlKey || response.code in changedRangeStatuses) throw RemoteContentChanged()
                if (response.code == 200 && etag != expected.etag) throw RemoteContentChanged()
            }
            if (response.code in unsupportedRangeStatuses) throw RemoteRangeUnsupported()
            response.checkStatus()
            if (response.code != 206) throw RemoteRangeUnsupported()
            if (expected != null && (etag != expected.etag || response.request.header("If-Range") != expected.etag)) {
                throw RemoteContentChanged()
            }
            if (etag == null) throw RemoteRangeUnsupported()

            val encodings = response.headers.values("Content-Encoding")
            if (encodings.isNotEmpty() && !encodings.singleOrNull().equals("identity", ignoreCase = true)) {
                throw RemoteRangeUnsupported()
            }
            val range = response.headers.values("Content-Range").singleOrNull()?.let(AcceptedRange::parse)
                ?: throw RemoteRangeUnsupported()
            if (expected != null && range.total != expected.length) throw RemoteContentChanged()
            if (!requested.matches(range)) throw RemoteRangeUnsupported()
            val body = response.body
            val declaredBytes = body.contentLength()
            val multipart = body.contentType()?.let { it.type == "multipart" && it.subtype == "byteranges" } == true
            if (multipart || declaredBytes >= 0 && declaredBytes != range.count) throw RemoteRangeUnsupported()

            val version = RemoteVersion(etag = etag, length = range.total, rangeUrlKey = effectiveUrlKey)
            val checked = CheckedRangeInput(body.byteStream(), range.count, context::ensureActive)
            val result = consume(response, range, version, checked)
            checked.verifyEnd()
            result
        }
    }

    suspend fun download(
        location: RemoteLocation,
        account: RemoteAccount?,
        target: File,
        cached: RemoteFileInfo?,
        expected: RemoteVersion?,
        onProgress: (RemoteDownloadProgress) -> Unit,
    ): RemoteFileInfo? = transfer(location, account, cached, expected, discard = { target.delete() }) { input, total, check ->
        saveBody(input, target, total, spaceAllocator, check, onProgress)
    }

    suspend fun readImage(
        location: RemoteLocation,
        account: RemoteAccount?,
        expected: RemoteVersion?,
        onProgress: (RemoteDownloadProgress) -> Unit,
    ): Pair<ByteArray, RemoteVersion> {
        var bytes = ByteArray(0)
        val info = transfer(location, account, cached = null, expected) { input, total, check ->
            val output = RemoteImageBuffer(total)
            copyRemoteBody(input, output, total, check, onProgress).also { bytes = output.bytes() }
        }
        return bytes to checkNotNull(info).version
    }

    private suspend fun transfer(
        location: RemoteLocation,
        account: RemoteAccount?,
        cached: RemoteFileInfo?,
        expected: RemoteVersion?,
        discard: (() -> Unit)? = null,
        copyBody: (InputStream, Long?, () -> Unit) -> Pair<Long, String>,
    ): RemoteFileInfo? {
        val context = currentCoroutineContext()
        val candidate = cached?.takeIf { file ->
            expected == null || !expected.changed(file.version) && (!expected.canMatch || file.matches(expected))
        }
        return read(location, account, { url ->
            val builder = Request.Builder().url(url).header("Accept-Encoding", "identity")
            val sameCachedResource = candidate != null && candidate.effectiveUrlKey == remoteDigest(url.toString())
            if (sameCachedResource) {
                val version = checkNotNull(candidate).version
                if (version.etag != null) builder.header("If-None-Match", version.etag)
                else if (version.modified != null) builder.header("If-Modified-Since", version.modified)
            }
            if (expected?.etag?.startsWith('"') == true) builder.header("If-Match", expected.etag)
            else if (expected?.modified != null) builder.header("If-Unmodified-Since", expected.modified)
            builder
        }, discard = discard) { response ->
            val effectiveUrlKey = remoteDigest(response.request.url.toString())
            if (response.code == 304) {
                val hasConditionalHeader = response.request.header("If-None-Match") != null ||
                    response.request.header("If-Modified-Since") != null
                if (candidate?.effectiveUrlKey != effectiveUrlKey || !hasConditionalHeader) {
                    throw IOException("服务器返回了无效的缓存校验结果，请重试。")
                }
                return@read null
            }
            if (response.code == 412) throw RemoteContentChanged()
            response.checkStatus()
            if (response.code != 200) throw IOException("服务器未返回完整的文件。")
            val encoding = response.header("Content-Encoding")
            if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
                throw IOException("服务器未返回文件的原始字节。")
            }
            val body = response.body
            val responseVersion = RemoteVersion(
                etag = response.header("ETag").asEntityTag(),
                modified = response.header("Last-Modified").asModifiedDate(),
                length = body.contentLength().takeIf { it >= 0 },
            )
            if (expected?.changed(responseVersion) == true) throw RemoteContentChanged()
            val usedMatch = response.request.header("If-Match") != null
            val usedDate = response.request.header("If-Unmodified-Since") != null
            if (expected?.etag != null && responseVersion.etag == null && !usedMatch && !usedDate) throw RemoteContentChanged()
            val totalBytes = responseVersion.length ?: expected?.length
            val (bytes, hash) = copyBody(body.byteStream(), totalBytes, context::ensureActive)
            val actual = RemoteVersion(
                etag = responseVersion.etag ?: expected?.etag?.takeIf { usedMatch },
                modified = responseVersion.modified ?: expected?.modified?.takeIf { usedMatch || usedDate },
                length = bytes,
                sha256 = hash,
            )
            if (expected?.changed(actual) == true) throw RemoteContentChanged()
            RemoteFileInfo(actual, effectiveUrlKey)
        }
    }

    private suspend fun <T> read(
        location: RemoteLocation,
        account: RemoteAccount?,
        request: (HttpUrl) -> Request.Builder,
        discard: (() -> Unit)? = null,
        consume: (Response) -> T,
    ): T {
        var url = location.url
        var retried = false
        repeat(6) {
            if (!url.canRead(allowHttp = account != null) || account?.permits(url) == false) {
                throw IOException("远程直链须使用 HTTPS，WebDAV 地址须位于已连接的目录中。")
            }
            val builder = request(url)
            if (account != null && (account.username.isNotEmpty() || account.password.isNotEmpty())) {
                builder.header("Authorization", Credentials.basic(account.username, account.password, Charsets.UTF_8))
            }
            val httpRequest = builder.build()
            val readResponse: (Response) -> RemoteResponse<T> = { response ->
                if (response.code in redirectCodes) {
                    val nextUrl = response.header("Location")?.let(url::resolve)
                        ?: throw IOException("服务器返回的跳转地址无效。")
                    RemoteResponse.Redirect(nextUrl)
                } else {
                    RemoteResponse.Final(consume(response))
                }
            }
            val result = try {
                awaitResponse(httpRequest, discard, readResponse)
            } catch (failure: RemoteUnavailable) {
                val canRetry = account != null && failure.canRetry && !retried
                if (!canRetry) throw failure
                // 重新发起同一个只读请求，沿用请求的鉴权和版本约束。
                retried = true
                delay(250)
                awaitResponse(httpRequest, discard, readResponse)
            }
            when (result) {
                is RemoteResponse.Redirect -> url = result.url
                is RemoteResponse.Final -> return result.value
            }
        }
        throw IOException("服务器返回过多的跳转。")
    }

    private suspend fun <T> awaitResponse(
        request: Request,
        discard: (() -> Unit)?,
        consume: (Response) -> T,
    ): T {
        val call = client.newCall(request)
        val cleanup = discard?.let(::ResponseFileCleanup)
        try {
            return suspendCancellableCoroutine<T> { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                if (!continuation.isActive) return@suspendCancellableCoroutine
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        val failure = when (e) {
                            is SSLHandshakeException, is SSLPeerUnverifiedException -> IOException("无法验证 HTTPS 服务器证书。", e)
                            is ProtocolException -> IOException("服务器返回了无效的 HTTP 响应。", e)
                            else -> RemoteUnavailable(e, canRetry = e.isInterruptedRead())
                        }
                        continuation.resumeWithException(failure)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (!continuation.isActive || cleanup?.claimBody() == false) {
                            response.close()
                            return
                        }
                        val result = try {
                            runCatching {
                                response.use {
                                    try {
                                        consume(it)
                                    } catch (failure: Throwable) {
                                        // 拒绝 Range 探测时中断完整响应，避免丢弃响应前仍传完整包。
                                        call.cancel()
                                        throw failure
                                    }
                                }
                            }
                        } finally {
                            cleanup?.finishBody()
                        }
                        result.fold(continuation::resume, continuation::resumeWithException)
                    }
                })
            }.also { currentCoroutineContext().ensureActive() }
        } catch (failure: Throwable) {
            cleanup?.discardAfterBody()
            throw failure
        }
    }

    private fun Response.checkStatus() {
        if (isSuccessful) return
        when (code) {
            401, 403 -> throw IOException("远程来源拒绝访问，请检查用户名、密码和目录权限。")
            404, 410 -> throw RemoteMissing("远程文件不存在或已移动，请刷新来源。")
            408, 429, in 500..599 -> {
                val retryAfter = header("Retry-After")?.trim()
                val canRetryNow = retryAfter == null || retryAfter == "0"
                val canRetry = code in retryableStatuses && canRetryNow && priorResponse?.code != code
                throw RemoteUnavailable(canRetry = canRetry)
            }
            else -> throw IOException("远程服务器返回 HTTP $code。")
        }
    }

    private companion object {
        val redirectCodes = setOf(301, 302, 303, 307, 308)
        val unsupportedRangeStatuses = setOf(400, 405, 416, 501)
        val changedRangeStatuses = setOf(404, 410, 412, 416)
        val retryableStatuses = setOf(408, 502, 503, 504)
        val propfind = """<?xml version="1.0" encoding="utf-8"?>
            <propfind xmlns="DAV:"><prop><resourcetype/><displayname/><getcontenttype/>
            <getcontentlength/><getetag/><getlastmodified/></prop></propfind>
        """.trimIndent()
    }
}

private class ResponseFileCleanup(private val discard: () -> Unit) {
    private val bodyClaimed = AtomicBoolean(false)
    private val bodyFinished = CompletableDeferred<Unit>()

    fun claimBody(): Boolean = bodyClaimed.compareAndSet(false, true)

    fun finishBody() {
        bodyFinished.complete(Unit)
    }

    suspend fun discardAfterBody() {
        // 取消先取得写入权时，无需等待仍在 OkHttp 队列中的回调。
        // 已开始写入则等回调关闭文件，避免 Windows 因打开的句柄拒绝删除。
        if (!claimBody()) withContext(NonCancellable) { bodyFinished.await() }
        discard()
    }
}

private data class RequestedRange(val first: Long?, val count: Int) {
    init {
        require(count > 0)
        require(first == null || first in 0..Long.MAX_VALUE - count)
    }

    val header: String = if (first == null) "bytes=-$count" else "bytes=$first-${first + count - 1}"

    fun matches(result: AcceptedRange): Boolean {
        val size = if (first == null) minOf(count.toLong(), result.total) else count.toLong()
        val start = first ?: result.total - size
        return result.first == start && result.count == size
    }
}

private data class AcceptedRange(val first: Long, val last: Long, val total: Long) {
    val count: Long get() = last - first + 1

    companion object {
        private val syntax = Regex("bytes ([0-9]{1,19})-([0-9]{1,19})/([0-9]{1,19})", RegexOption.IGNORE_CASE)

        fun parse(header: String): AcceptedRange? {
            val fields = syntax.matchEntire(header.trim())?.groupValues ?: return null
            val first = fields[1].toLongOrNull() ?: return null
            val last = fields[2].toLongOrNull() ?: return null
            val total = fields[3].toLongOrNull() ?: return null
            if (last < first || last >= total) return null
            return AcceptedRange(first, last, total)
        }
    }
}

private class CheckedRangeInput(
    private val input: InputStream,
    private var remaining: Long,
    private val checkCancellation: () -> Unit,
) : InputStream() {
    override fun read(): Int {
        if (remaining == 0L) return -1
        val byte = readBody { input.read() }
        if (byte < 0) throw RemoteRangeUnsupported()
        remaining--
        return byte
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return -1
        val count = readBody { input.read(buffer, offset, minOf(remaining, length.toLong()).toInt()) }
        if (count < 0) throw RemoteRangeUnsupported()
        remaining -= count
        return count
    }

    fun verifyEnd() {
        if (remaining != 0L || readBody { input.read() } != -1) throw RemoteRangeUnsupported()
    }

    private inline fun readBody(read: () -> Int): Int {
        checkCancellation()
        return try {
            read()
        } catch (_: ProtocolException) {
            throw RemoteRangeUnsupported()
        } catch (failure: IOException) {
            throw RemoteUnavailable(failure, canRetry = failure.isInterruptedRead())
        }
    }
}

private fun IOException.isInterruptedRead(): Boolean =
    this is SocketException || this is SocketTimeoutException || this is EOFException || cause is EOFException

internal fun InputStream.readRangeBytes(count: Int): ByteArray {
    val bytes = ByteArray(count)
    var offset = 0
    while (offset < count) {
        val size = read(bytes, offset, count - offset)
        if (size < 0) throw EOFException("远程压缩包的分段数据不完整。")
        offset += size
    }
    return bytes
}

private sealed interface RemoteResponse<out T> {
    data class Redirect(val url: HttpUrl) : RemoteResponse<Nothing>
    data class Final<T>(val value: T) : RemoteResponse<T>
}

internal fun parseRemoteUrl(input: String, allowHttp: Boolean = false): HttpUrl =
    input.trim().toHttpUrlOrNull()?.takeIf { it.canRead(allowHttp) } ?: throw IOException(
        if (allowHttp) "请输入有效的 HTTP 或 HTTPS WebDAV 地址，用户名和密码请单独填写。"
        else "请输入有效的 HTTPS 压缩包链接。"
    )

internal fun HttpUrl.asRemoteFolder(): HttpUrl =
    if (encodedPath.endsWith('/')) this else newBuilder().addPathSegment("").build()

internal fun HttpUrl.safePath(): Boolean = pathSegments.none { segment ->
    segment == "." || segment == ".." || segment.any { it == '/' || it == '\\' || it.isISOControl() }
}

internal fun HttpUrl.isSameOrigin(other: HttpUrl): Boolean =
    scheme == other.scheme && host == other.host && port == other.port

internal fun HttpUrl.folderSegments(): List<String> =
    if (pathSegments.lastOrNull() == "") pathSegments.dropLast(1) else pathSegments

internal fun List<String>.startsWithSegments(prefix: List<String>): Boolean = take(prefix.size) == prefix

internal fun String?.asEntityTag(): String? = this?.trim()?.takeIf { value ->
    val tag = value.removePrefix("W/")
    tag.length >= 2 && tag.startsWith('"') && tag.endsWith('"') &&
        tag.substring(1, tag.lastIndex).all { it.code in 0x21..0x7e && it != '"' }
}

internal fun String?.asStrongEntityTag(): String? = asEntityTag()?.takeIf { it.length <= 1024 && it.startsWith('"') }

internal fun String?.asModifiedDate(): String? = this?.trim()?.takeIf { value ->
    value.length in 16..64 && value.endsWith(" GMT") && value.all { it.code in 0x20..0x7e }
}

internal fun remoteDigest(input: String): String =
    MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).remoteHex()

private fun HttpUrl.canRead(allowHttp: Boolean): Boolean =
    (isHttps || allowHttp && scheme == "http") && encodedUsername.isEmpty() && encodedPassword.isEmpty() && fragment == null

private fun String.encodeRemoteField(): String = Base64.getUrlEncoder().withoutPadding()
    .encodeToString(toByteArray(Charsets.UTF_8))

private fun String.decodeRemoteField(): String = Base64.getUrlDecoder().decode(this).toString(Charsets.UTF_8)

internal fun ByteArray.remoteHex(): String = joinToString("") { "%02x".format(it) }

private fun saveBody(
    input: InputStream,
    target: File,
    expectedBytes: Long?,
    allocator: RemoteSpaceAllocator,
    checkCancellation: () -> Unit,
    onProgress: (RemoteDownloadProgress) -> Unit,
): Pair<Long, String> {
    val writes = RemoteWriteFailures("可用空间不足，无法下载远程文件。", "无法写入正在下载的远程文件。")
    val stream = writes.handle { target.outputStream() }
    return writes.protect(stream).use { output ->
        checkCancellation()
        writes.handle { stream.allocateRemoteBytes(allocator, expectedBytes) }
        checkCancellation()
        val buffered = output.buffered()
        copyRemoteBody(input, buffered, expectedBytes, checkCancellation, onProgress).also { buffered.flush() }
    }
}

private fun copyRemoteBody(
    input: InputStream,
    output: OutputStream,
    expectedBytes: Long?,
    checkCancellation: () -> Unit,
    onProgress: (RemoteDownloadProgress) -> Unit,
): Pair<Long, String> {
    val sha = MessageDigest.getInstance("SHA-256")
    var transferred = 0L
    var lastProgress = System.nanoTime()
    onProgress(RemoteDownloadProgress(0, expectedBytes))
    val buffer = ByteArray(64 * 1024)
    while (true) {
        checkCancellation()
        val count = try {
            input.read(buffer)
        } catch (failure: IOException) {
            throw RemoteUnavailable(failure)
        }
        if (count < 0) break
        transferred += count
        if (expectedBytes != null && transferred > expectedBytes) throw ProtocolException("远程文件的长度与声明不符。")
        sha.update(buffer, 0, count)
        output.write(buffer, 0, count)
        val now = System.nanoTime()
        if (now - lastProgress >= TimeUnit.MILLISECONDS.toNanos(80)) {
            onProgress(RemoteDownloadProgress(transferred, expectedBytes))
            lastProgress = now
        }
    }
    if (transferred == 0L || expectedBytes != null && transferred != expectedBytes) {
        throw IOException("远程文件未下载完整，请重试。")
    }
    onProgress(RemoteDownloadProgress(transferred, expectedBytes ?: transferred))
    return transferred to sha.digest().remoteHex()
}

// 在线解码需要保留压缩字节供分块读取，限制单页和未知长度的响应以控制堆占用。
internal class RemoteImageBuffer(expectedBytes: Long?) : OutputStream() {
    private val limit = 32 * 1024 * 1024
    private var count = 0
    private var buffer: ByteArray

    init {
        if (expectedBytes != null && expectedBytes > limit) throw RemoteImageTooLarge()
        buffer = ByteArray(expectedBytes?.toInt() ?: 64 * 1024)
    }

    override fun write(value: Int) {
        reserve(1)
        buffer[count++] = value.toByte()
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        reserve(length)
        bytes.copyInto(buffer, count, offset, offset + length)
        count += length
    }

    private fun reserve(length: Int) {
        if (length > limit - count) throw RemoteImageTooLarge()
        val needed = count + length
        if (needed > buffer.size) buffer = buffer.copyOf(maxOf(needed, minOf(limit, buffer.size * 2)))
    }

    fun bytes(): ByteArray = if (count == buffer.size) buffer else buffer.copyOf(count)
}

internal class RemoteWriteFailures(
    private val diskFullMessage: String,
    private val writeFailureMessage: String? = null,
) {
    fun <T> handle(write: () -> T): T = try {
        write()
    } catch (failure: IOException) {
        if (failure.isRemoteDiskFull()) throw IOException(diskFullMessage, failure)
        if (writeFailureMessage != null) throw IOException(writeFailureMessage, failure)
        throw failure
    }

    fun protect(output: OutputStream): OutputStream = object : OutputStream() {
        override fun write(value: Int) = handle { output.write(value) }
        override fun write(buffer: ByteArray, offset: Int, length: Int) = handle { output.write(buffer, offset, length) }
        override fun flush() = handle { output.flush() }
        override fun close() = handle { output.close() }
    }
}

private val remoteDiskFullCode = Regex("(^|:\\s*)(ENOSPC|EDQUOT)(?:\\s|\\(|$)", RegexOption.IGNORE_CASE)

internal fun IOException.isRemoteDiskFull(): Boolean {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = this
    var hasErrno = false
    var matchedMessage = false
    while (current != null && seen.add(current)) {
        if (current is RemoteInsufficientSpace) return true
        if (current is ErrnoException) {
            hasErrno = true
            if (current.errno == OsConstants.ENOSPC || current.errno == OsConstants.EDQUOT) return true
        } else if (current.message?.let(remoteDiskFullCode::containsMatchIn) == true) {
            matchedMessage = true
        }
        current = current.cause
    }
    return !hasErrno && matchedMessage
}
