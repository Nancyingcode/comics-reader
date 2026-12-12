package io.github.kai.reader

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.tencent.tinker.lib.service.AbstractResultService
import com.tencent.tinker.lib.service.PatchResult
import com.tencent.tinker.lib.tinker.Tinker
import com.tencent.tinker.loader.shareutil.ShareConstants
import com.tencent.tinker.loader.shareutil.ShareTinkerInternals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object ReaderUpdates {
    private const val MAX_PATCH = 20L * 1024 * 1024
    private val running = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(90, TimeUnit.SECONDS).build()
    }
    private val message = MutableStateFlow<String?>(null)
    val status = message.asStateFlow()

    fun dismiss() { message.value = null }
    fun localNetworkDenied() { message.value = "请在系统设置中允许阅读器访问本地网络，再检查更新。" }

    fun check(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val app = context.applicationContext
        message.value = "正在检查热更新…"
        scope.launch {
            try {
                fetch(app)
            } catch (e: Exception) {
                message.value = "热更新失败，可重试：" + (e.localizedMessage ?: "无法读取补丁")
            } finally {
                running.set(false)
            }
        }
    }

    private fun fetch(app: Context) {
        val query = app.getString(R.string.kai_ota_query_url).toHttpUrl()
        require(query.isHttps)
        val tinker = Tinker.with(app)
        @Suppress("DEPRECATION") // API 26–27 only expose the legacy signing certificate field.
        val info = app.packageManager.getPackageInfo(app.packageName,
            if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)
        @Suppress("DEPRECATION") // The legacy fields are needed on the minimum supported API.
        val certificate = if (Build.VERSION.SDK_INT >= 28) info.signingInfo!!.apkContentsSigners.single()
            else info.signatures!!.single()
        val apkHash = File(app.applicationInfo.sourceDir).inputStream().use { digest(it) }
        @Suppress("DEPRECATION") // API 26–27 have no longVersionCode.
        val version = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        val url = query.newBuilder()
            .addQueryParameter("packageName", app.packageName)
            .addQueryParameter("versionCode", version.toString())
            .addQueryParameter("tinkerId", ShareTinkerInternals.getManifestTinkerID(app))
            .addQueryParameter("apkSha256", apkHash)
            .addQueryParameter("certSha256", certificate.toByteArray().inputStream().use { digest(it) })
        val currentPatch = tinker.tinkerLoadResultIfPresent?.takeIf { it.loadCode == 0 }?.currentVersion
        if (currentPatch != null) url.addQueryParameter("currentPatch", currentPatch)
        val client = http.withOtaDiscovery(app, query)
        val update = client.newCall(Request.Builder().url(url.build()).build()).execute().use {
            check(it.isSuccessful) { "查询服务返回 HTTP " + it.code }
            val source = it.body.source()
            require(!source.request(32 * 1024L + 1)) { "查询响应过大" }
            JSONObject(source.readUtf8())
        }
        if (!update.getBoolean("updateAvailable")) {
            message.value = if (currentPatch != null) "当前补丁已是最新" else "当前宿主没有可用补丁"
            return
        }
        val size = update.getLong("bytes")
        val sha = update.getString("sha256")
        require(size in 1..MAX_PATCH && sha.matches(Regex("[a-f0-9]{64}")))
        val download = requireNotNull(query.resolve(update.getString("downloadPath")))
        require(download.isHttps && download.host == query.host && download.port == query.port && download.username.isEmpty() && download.password.isEmpty())
        val folder = File(app.noBackupFilesDir, "reader-patches").apply { mkdirs() }
        val file = File(folder, sha + ".apk")
        val temp = File(folder, "download.part")
        message.value = "正在下载补丁 " + update.getInt("version")
        try {
            client.newCall(Request.Builder().url(download).build()).execute().use { response ->
                check(response.isSuccessful) { "下载服务返回 HTTP " + response.code }
                val actual = temp.outputStream().use { digest(response.body.byteStream(), it, size) }
                require(temp.length() == size && actual == sha) { "补丁摘要或长度不匹配" }
            }
            check(temp.renameTo(file)) { "无法暂存补丁" }
            message.value = "补丁已下载，正在验证并合成"
            val result = tinker.patchListener.onPatchReceived(file.absolutePath)
            if (result != ShareConstants.ERROR_PATCH_OK) {
                if (result != ShareConstants.ERROR_PATCH_RUNNING) file.delete()
                error("补丁未接收（" + result + "）")
            }
        } finally { temp.delete() }
    }

    private fun digest(input: InputStream, output: OutputStream? = null, limit: Long = Long.MAX_VALUE): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32768)
        var size = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            size += count
            require(size <= limit) { "补丁超过登记长度" }
            hash.update(buffer, 0, count)
            output?.write(buffer, 0, count)
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    fun finished(success: Boolean) {
        message.value = if (success) "补丁已就绪，下次冷启动生效" else "补丁验证或合成失败，可重新检查"
    }
}

class ReaderPatchResultService : AbstractResultService() {
    override fun onPatchResult(result: PatchResult?) {
        if (result == null) return
        // Reading sessions must survive staging; Tinker selects the patch at the next cold start.
        result.rawPatchFilePath?.let { path ->
            val file = File(path)
            if (file.parentFile == File(noBackupFilesDir, "reader-patches")) file.delete()
        }
        ReaderUpdates.finished(result.isSuccess)
    }
}
