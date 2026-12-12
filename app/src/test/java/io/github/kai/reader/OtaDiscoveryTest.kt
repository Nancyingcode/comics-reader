package io.github.kai.reader

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class OtaDiscoveryTest {
    private val endpoint = "https://reader.local:8443/v1/channels/test/tinker/updates".toHttpUrl()
    private val attributes = mapOf("v" to "1", "host" to "reader.local", "channel" to "test")
        .mapValues { it.value.encodeToByteArray() }
    private val lan = InetAddress.getByName("192.168.1.3")
    private val other = InetAddress.getByName("192.168.1.4")
    private val system = object : Dns {
        override fun lookup(hostname: String) = listOf(other)
    }

    @Test
    fun `only accept a matching local service`() {
        assertTrue(endpoint.matchesOtaService(8443, attributes, lan))
        assertFalse(endpoint.matchesOtaService(443, attributes, lan))
        assertFalse(endpoint.matchesOtaService(8443, attributes, null))
        assertFalse(endpoint.matchesOtaService(8443, attributes, InetAddress.getByName("127.0.0.1")))
        assertFalse(endpoint.matchesOtaService(8443, attributes, InetAddress.getByName("203.0.113.1")))
        for (key in attributes.keys) {
            assertFalse(endpoint.matchesOtaService(8443, attributes - key, lan))
            val wrong = attributes + (key to "wrong".encodeToByteArray())
            assertFalse(endpoint.matchesOtaService(8443, wrong, lan))
        }
    }

    @Test
    fun `discovery affects only the compiled host and does not cache a previous address`() {
        var current = lan
        val dns = OtaDns(endpoint, system) { current }
        assertEquals(listOf(other), dns.lookup("unrelated.local"))
        assertEquals(listOf(lan), dns.lookup(endpoint.host))
        current = other
        assertEquals(listOf(other), dns.lookup(endpoint.host))
    }

    @Test
    fun `system resolution remains available on timeout and unsupported devices`() {
        val timeout = OtaDns(endpoint, system) { null }
        val unsupported = OtaDns(endpoint, system) { throw IllegalStateException() }
        assertEquals(listOf(other), timeout.lookup(endpoint.host))
        assertEquals(listOf(other), unsupported.lookup(endpoint.host))
    }
}
