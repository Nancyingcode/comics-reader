package io.github.kai.reader

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val SERVICE_TYPE = "_kai-ota._tcp"
private const val DISCOVERY_MS = 3_500L

internal fun OkHttpClient.withOtaDiscovery(app: Context, endpoint: HttpUrl): OkHttpClient {
    if (!endpoint.isHttps || !endpoint.host.endsWith(".local")) return this
    val dns = OtaDns(endpoint, dns) {
        val manager = app.getSystemService(NsdManager::class.java)
        manager?.let { OtaLookup(it, endpoint).find() }
    }
    return newBuilder().dns(dns).build()
}

// 仅替换连接地址。URL、SNI、证书校验和下载同源限制始终使用宿主内置的 HTTPS 渠道。
internal class OtaDns(
    private val endpoint: HttpUrl,
    private val fallback: Dns,
    private val discover: () -> InetAddress?,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (hostname != endpoint.host) return fallback.lookup(hostname)
        val address = try {
            discover()
        } catch (_: RuntimeException) {
            // 部分系统没有可用的 NSD 服务，仍允许原有的系统 mDNS 解析。
            null
        }
        return address?.let { listOf(it) } ?: fallback.lookup(hostname)
    }
}

internal fun HttpUrl.matchesOtaService(port: Int, attributes: Map<String, ByteArray>, address: InetAddress?): Boolean {
    val channel = pathSegments.getOrNull(2) ?: return false
    val matchesPath = pathSegments == listOf("v1", "channels", channel, "tinker", "updates")
    val local = address is Inet4Address && (address.isSiteLocalAddress || address.isLinkLocalAddress)
    return matchesPath && local && port == this.port && attributes["v"]?.decodeToString() == "1" &&
        attributes["host"]?.decodeToString() == host && attributes["channel"]?.decodeToString() == channel
}

// 每次 DNS 查询持有独立监听器，避免换网后复用旧地址或迟到的回调覆盖下一次查询。
private class OtaLookup(private val manager: NsdManager, private val endpoint: HttpUrl) : NsdManager.DiscoveryListener {
    private val done = CountDownLatch(1)
    private val resolving = AtomicBoolean()
    private var address: InetAddress? = null

    fun find(): InetAddress? {
        manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, this)
        return try {
            if (done.await(DISCOVERY_MS, TimeUnit.MILLISECONDS)) address else null
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw UnknownHostException("OTA discovery interrupted").apply { initCause(interrupted) }
        } finally {
            done.countDown()
            runCatching { manager.stopServiceDiscovery(this) }
        }
    }

    @Suppress("DEPRECATION") // API 26–33 没有 ServiceInfoCallback，兼容旧版头显的一次性解析。
    override fun onServiceFound(service: NsdServiceInfo) {
        val matches = service.serviceType.trim('.') == SERVICE_TYPE &&
            service.serviceName == endpoint.host.removeSuffix(".local")
        if (!matches || done.count == 0L || !resolving.compareAndSet(false, true)) return
        runCatching { manager.resolveService(service, resolver) }.onFailure { done.countDown() }
    }

    // Android 按监听器对象标识在途操作，发现和解析不能共用同一实例。
    private val resolver = object : NsdManager.ResolveListener {
        @Suppress("DEPRECATION") // 旧版 NSD 仅提供单个地址，当前平台只在 IPv4 网卡广播。
        override fun onServiceResolved(service: NsdServiceInfo) {
            if (done.count == 0L) return
            if (endpoint.matchesOtaService(service.port, service.attributes, service.host)) {
                address = service.host
                Log.i("ReaderOTA", "NSD resolved matching LAN service")
            }
            done.countDown()
        }

        override fun onResolveFailed(service: NsdServiceInfo, errorCode: Int) = done.countDown()
    }

    override fun onStartDiscoveryFailed(type: String, errorCode: Int) = done.countDown()
    override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit
    override fun onDiscoveryStarted(type: String) = Unit
    override fun onDiscoveryStopped(type: String) = done.countDown()
    override fun onServiceLost(service: NsdServiceInfo) = Unit
}
