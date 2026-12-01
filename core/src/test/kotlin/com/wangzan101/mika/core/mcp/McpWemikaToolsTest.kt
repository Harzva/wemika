package com.wangzan101.mika.core.mcp

import com.wangzan101.mika.core.remote.HttpRequest
import com.wangzan101.mika.core.remote.RemoteEndpoints
import com.wangzan101.mika.core.remote.RemoteTaskService
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class McpWemikaToolsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun eventHubLongPollsAndWakesOnNewEvent() = runBlocking {
        val hub = WemikaEventHub(maxEvents = 10)
        val initial = hub.poll(sinceSeq = 0, limit = 10, waitSeconds = 0)
        assertEquals(0, initial["count"]!!.jsonPrimitive.int)
        assertEquals(0L, initial["latest_seq"]!!.jsonPrimitive.long)

        val waiter = async { hub.poll(sinceSeq = 0, limit = 10, waitSeconds = 5) }
        delay(40)
        hub.append("crm_enrolled", "张三", mapOf("stage" to "沟通中"))
        val polled = waiter.await()
        assertEquals(1, polled["count"]!!.jsonPrimitive.int)
        assertEquals(1L, polled["next_seq"]!!.jsonPrimitive.long)
        val first = polled["events"]!!.jsonArray.first().jsonObject
        assertEquals("crm_enrolled", first["type"]!!.jsonPrimitive.content)
        assertEquals("张三", first["target"]!!.jsonPrimitive.content)
        assertEquals("沟通中", first["payload"]!!.jsonObject["stage"]!!.jsonPrimitive.content)
    }

    @Test
    fun remoteEndpointsExposesWemikaToolsAndTitle() = runBlocking {
        val hub = WemikaEventHub()
        val enrolled = mutableListOf<String>()
        val bridge = object : WemikaBridgePort {
            override fun status() = buildJsonObject {
                put("ok", true); put("flavor", "wemika"); put("package_name", "com.botstudio.wemika")
            }
            override fun crmSummary(query: String?, limit: Int, includeAnalysis: Boolean) = buildJsonObject {
                put("ok", true); put("total", enrolled.size)
            }
            override fun crmEnroll(
                target: String,
                stage: String?,
                note: String?,
                followUp: String?,
                dealValue: Double?,
                alias: String?,
            ): JsonObject {
                enrolled.add(target)
                hub.append("crm_enrolled", target, mapOf("stage" to (stage ?: "新线索")))
                return buildJsonObject { put("ok", true); put("display_name", target) }
            }
            override fun crmControl(action: String, target: String?, reason: String?, followUp: String?) = buildJsonObject {
                put("ok", true); put("action", action)
            }
            override fun momentsReview(contact: String?) = buildJsonObject {
                put("ok", true); put("contact", contact ?: "")
            }
            override suspend fun pollEvents(sinceSeq: Long, limit: Int, waitSeconds: Int) =
                hub.poll(sinceSeq, limit, waitSeconds)
        }

        val endpoints = RemoteEndpoints(FakeRemoteTasks(), "0.1.52", wemika = bridge)
        fun rpc(body: String): JsonObject {
            val req = HttpRequest(
                method = "POST",
                path = McpRpc.PATH,
                headers = mapOf("content-type" to "application/json", "accept" to "application/json"),
                body = body.toByteArray(Charsets.UTF_8),
                remote = InetAddress.getLoopbackAddress(),
            )
            val res = endpoints.handle(req)
            assertEquals(200, res.status)
            return json.parseToJsonElement(res.body.toString(Charsets.UTF_8)).jsonObject
        }

        val init = rpc("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"bot-studio","version":"1.0"}}}""")
        assertEquals("WeMika", init["result"]!!.jsonObject["serverInfo"]!!.jsonObject["title"]!!.jsonPrimitive.content)

        val list = rpc("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
        val names = list["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue(McpWemikaTools.STATUS in names)
        assertTrue(McpWemikaTools.CRM_SUMMARY in names)
        assertTrue(McpWemikaTools.CRM_ENROLL in names)
        assertTrue(McpWemikaTools.CRM_CONTROL in names)
        assertTrue(McpWemikaTools.MOMENTS_REVIEW in names)
        assertTrue(McpWemikaTools.EVENTS_POLL in names)

        val enrolledRes = rpc("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"wemika_crm_enroll","arguments":{"target":"王总","stage":"已报价"}}}""")
        assertEquals("王总", enrolledRes["result"]!!.jsonObject["structuredContent"]!!.jsonObject["display_name"]!!.jsonPrimitive.content)

        val polled = rpc("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"wemika_events_poll","arguments":{"since_seq":0}}}""")
        assertEquals(1, polled["result"]!!.jsonObject["structuredContent"]!!.jsonObject["count"]!!.jsonPrimitive.int)
    }

    @Test
    fun mcpTaskToolsDispatchesWemikaStatus() = runBlocking {
        val hub = WemikaEventHub()
        val bridge = object : WemikaBridgePort {
            override fun status() = buildJsonObject { put("ok", true); put("flavor", "wemika") }
            override fun crmSummary(query: String?, limit: Int, includeAnalysis: Boolean) = buildJsonObject { put("ok", true) }
            override fun crmEnroll(target: String, stage: String?, note: String?, followUp: String?, dealValue: Double?, alias: String?) = buildJsonObject { put("ok", true) }
            override fun crmControl(action: String, target: String?, reason: String?, followUp: String?) = buildJsonObject { put("ok", true) }
            override fun momentsReview(contact: String?) = buildJsonObject { put("ok", true) }
            override suspend fun pollEvents(sinceSeq: Long, limit: Int, waitSeconds: Int) = hub.poll(sinceSeq, limit, waitSeconds)
        }
        val tools = McpTaskTools(RemoteTaskService(FakeRemoteTasks()), wemika = bridge)
        val out = tools.call(McpWemikaTools.STATUS, buildJsonObject {})
        assertEquals("wemika", out["flavor"]!!.jsonPrimitive.content)
    }

    @Test
    fun wemikaStatusSnapshotSerializesNodeCapabilitiesWithoutSecrets() = runBlocking {
        val snapshot = WemikaStatusSnapshot(
            flavor = "wemika",
            packageName = "com.botstudio.wemika",
            sdkInt = 35,
            supportsNativeVirtualDisplay = true,
            pollingStatus = "running",
            crmContactCount = 12,
            autoReplyEnabledCount = 4,
            momentsArchiveContacts = 3,
            latestEventSeq = 27L,
            lanEnabled = true,
            usbEnabled = true,
            mcpPort = 8766,
            lanAddresses = listOf("192.168.31.110", "100.96.0.12"),
            lanUrls = listOf("http://192.168.31.110:8766/mcp", "http://100.96.0.12:8766/mcp"),
            relayPaired = true,
            relayEnabled = false,
            relayState = "off",
            parallelMaxSeats = 2,
            taskCapacity = 4,
        )
        val hub = WemikaEventHub()
        val bridge = object : WemikaBridgePort {
            override fun statusSnapshot(): WemikaStatusSnapshot = snapshot
            override fun crmSummary(query: String?, limit: Int, includeAnalysis: Boolean) = buildJsonObject { put("ok", true) }
            override fun crmEnroll(target: String, stage: String?, note: String?, followUp: String?, dealValue: Double?, alias: String?) = buildJsonObject { put("ok", true) }
            override fun crmControl(action: String, target: String?, reason: String?, followUp: String?) = buildJsonObject { put("ok", true) }
            override fun momentsReview(contact: String?) = buildJsonObject { put("ok", true) }
            override suspend fun pollEvents(sinceSeq: Long, limit: Int, waitSeconds: Int) = hub.poll(sinceSeq, limit, waitSeconds)
        }

        val tools = McpTaskTools(RemoteTaskService(FakeRemoteTasks()), wemika = bridge)
        val out = tools.call(McpWemikaTools.STATUS, buildJsonObject {})
        assertTrue(out["ok"]!!.jsonPrimitive.boolean)
        assertEquals("wemika", out["flavor"]!!.jsonPrimitive.content)
        assertEquals("com.botstudio.wemika", out["package_name"]!!.jsonPrimitive.content)
        assertEquals(35, out["sdk_int"]!!.jsonPrimitive.int)
        assertTrue(out["supports_native_virtual_display"]!!.jsonPrimitive.boolean)
        assertEquals("running", out["polling_status"]!!.jsonPrimitive.content)
        assertEquals(12, out["crm_contact_count"]!!.jsonPrimitive.int)
        assertEquals(4, out["auto_reply_enabled_count"]!!.jsonPrimitive.int)
        assertEquals(3, out["moments_archive_contacts"]!!.jsonPrimitive.int)
        assertEquals(27L, out["latest_event_seq"]!!.jsonPrimitive.long)
        assertTrue(out["lan_enabled"]!!.jsonPrimitive.boolean)
        assertTrue(out["usb_enabled"]!!.jsonPrimitive.boolean)
        assertEquals(8766, out["mcp_port"]!!.jsonPrimitive.int)
        assertEquals(
            listOf("192.168.31.110", "100.96.0.12"),
            out["lan_addresses"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("http://192.168.31.110:8766/mcp", "http://100.96.0.12:8766/mcp"),
            out["lan_urls"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertTrue(out["relay_paired"]!!.jsonPrimitive.boolean)
        assertFalse(out["relay_enabled"]!!.jsonPrimitive.boolean)
        assertEquals("off", out["relay_state"]!!.jsonPrimitive.content)
        assertEquals(2, out["parallel_max_seats"]!!.jsonPrimitive.int)
        assertEquals(4, out["task_capacity"]!!.jsonPrimitive.int)

        // Default status() delegates to statusSnapshot().toJson()
        assertEquals(out, bridge.status())

        // Read-only metadata must never contain secret/token/credential keys
        val forbiddenKeyFragments = listOf("token", "secret", "password", "key", "auth", "credential")
        out.keys.forEach { k ->
            assertFalse("Unexpected secret-like key in wemika_status: $k", forbiddenKeyFragments.any { k.lowercase().contains(it) })
        }

        // Verify legacy Android 11 / Redmi single-seat snapshot values serialize cleanly too
        val redmiJson = WemikaStatusSnapshot(
            packageName = "com.botstudio.wemika",
            sdkInt = 30,
            supportsNativeVirtualDisplay = false,
            lanEnabled = false,
            usbEnabled = true,
            mcpPort = 8766,
            relayPaired = false,
            relayEnabled = false,
            relayState = "off",
            parallelMaxSeats = 1,
            taskCapacity = 4,
        ).toJson()
        assertFalse(redmiJson["lan_enabled"]!!.jsonPrimitive.boolean)
        assertTrue(redmiJson["usb_enabled"]!!.jsonPrimitive.boolean)
        assertEquals(1, redmiJson["parallel_max_seats"]!!.jsonPrimitive.int)
        assertEquals(4, redmiJson["task_capacity"]!!.jsonPrimitive.int)
        assertTrue(redmiJson["lan_addresses"]!!.jsonArray.isEmpty())
        assertTrue(redmiJson["lan_urls"]!!.jsonArray.isEmpty())
    }

    private fun ipv4(a: Int, b: Int, c: Int, d: Int): InetAddress =
        InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()))

    /** Construct a raw 16-byte Inet6Address representing ::ffff:a.b.c.d (without JDK collapsing to Inet4Address). */
    private fun ipv6MappedIpv4(a: Int, b: Int, c: Int, d: Int): InetAddress =
        Inet6Address.getByAddress(
            null,
            byteArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0,
                0, 0, 0xFF.toByte(), 0xFF.toByte(),
                a.toByte(), b.toByte(), c.toByte(), d.toByte(),
            ),
            -1,
        )

    @Test
    fun isAllowedPrivateCallbackAddressClassifiesPrivatePublicCgnatAndIpv6MappedIpv4() {
        val allowed = listOf(
            // Loopback
            ipv4(127, 0, 0, 1),
            ipv4(127, 255, 255, 254),
            InetAddress.getByName("::1"),
            // RFC 1918 private networks
            ipv4(10, 0, 0, 1),
            ipv4(10, 255, 255, 254),
            ipv4(172, 16, 0, 1),
            ipv4(172, 31, 255, 254),
            ipv4(192, 168, 0, 1),
            ipv4(192, 168, 255, 254),
            // Tailscale / CGNAT (100.64.0.0/10)
            ipv4(100, 64, 0, 0),
            ipv4(100, 64, 1, 2),
            ipv4(100, 127, 255, 255),
            // IPv6 Unique Local Address (fc00::/7, including Tailscale fd7a:115c:a1e0::/48)
            InetAddress.getByName("fc00::1"),
            InetAddress.getByName("fd7a:115c:a1e0::1"),
            // Raw 16-byte IPv6-mapped private/loopback/CGNAT IPv4
            ipv6MappedIpv4(127, 0, 0, 1),
            ipv6MappedIpv4(10, 0, 0, 5),
            ipv6MappedIpv4(172, 16, 1, 2),
            ipv6MappedIpv4(192, 168, 1, 20),
            ipv6MappedIpv4(100, 64, 1, 2),
        )
        allowed.forEach { addr ->
            assertTrue("Expected allowed address: ${addr.hostAddress}", McpWemikaTools.isAllowedPrivateCallbackAddress(addr))
        }

        val rejected = listOf(
            // Public IPv4
            ipv4(8, 8, 8, 8),
            ipv4(1, 1, 1, 1),
            ipv4(93, 184, 216, 34),
            // RFC 1918 & CGNAT boundary neighbors
            ipv4(172, 15, 255, 255),
            ipv4(172, 32, 0, 0),
            ipv4(192, 167, 1, 1),
            ipv4(192, 169, 1, 1),
            ipv4(100, 63, 255, 255),
            ipv4(100, 128, 0, 0),
            // Cloud metadata & link-local IPv4
            ipv4(169, 254, 169, 254),
            ipv4(169, 254, 0, 1),
            // Unspecified, multicast, broadcast
            ipv4(0, 0, 0, 0),
            ipv4(224, 0, 0, 1),
            ipv4(255, 255, 255, 255),
            // IPv6 unspecified, link-local, multicast, public, NAT64, deprecated IPv4-compatible
            InetAddress.getByName("::"),
            InetAddress.getByName("fe80::1"),
            InetAddress.getByName("ff02::1"),
            InetAddress.getByName("2001:4860:4860::8888"),
            InetAddress.getByName("64:ff9b::127.0.0.1"),
            Inet6Address.getByAddress(
                null,
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 127, 0, 0, 1),
                -1,
            ),
            // Raw 16-byte IPv6-mapped public/metadata/unspecified/out-of-CGNAT IPv4
            ipv6MappedIpv4(8, 8, 8, 8),
            ipv6MappedIpv4(169, 254, 169, 254),
            ipv6MappedIpv4(0, 0, 0, 0),
            ipv6MappedIpv4(100, 63, 255, 255),
            ipv6MappedIpv4(100, 128, 0, 1),
        )
        rejected.forEach { addr ->
            assertFalse("Expected rejected address: ${addr.hostAddress}", McpWemikaTools.isAllowedPrivateCallbackAddress(addr))
        }
    }

    @Test
    fun setCallbackAllowsLoopbackAndPrivateHostsAndRejectsPublicUrls() = runBlocking {
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("http://127.0.0.1:41234/v1/mika/callback"))
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("https://127.0.0.1:41234/v1/mika/callback"))
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("http://localhost:41234/v1/mika/callback"))
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("http://[::1]:41234/v1/mika/callback"))
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("http://10.0.0.8:41234/v1/mika/callback"))
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("http://172.20.10.2:41234/v1/mika/callback"))
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("http://192.168.1.9:41234/v1/mika/callback"))
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("http://100.64.1.2:41234/v1/mika/callback"))
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("http://[fd7a:115c:a1e0::1]:41234/v1/mika/callback"))
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("http://[::ffff:127.0.0.1]:41234/v1/mika/callback"))
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("http://[::ffff:100.64.1.2]:41234/v1/mika/callback"))

        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("https://8.8.8.8/hook"))
        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("http://169.254.169.254/latest/meta-data/"))
        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("http://0.0.0.0:41234/hook"))
        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("http://[::]:41234/hook"))
        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("http://[fe80::1]:41234/hook"))
        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("http://[2001:4860:4860::8888]/hook"))
        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("http://[::ffff:8.8.8.8]/hook"))
        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("http://[::ffff:169.254.169.254]/latest/meta-data/"))
        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("http://100.63.255.255/hook"))
        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("http://100.128.0.1/hook"))
        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("ftp://127.0.0.1/hook"))
        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("http://127.0.0.1@8.8.8.8/hook"))
        assertFalse(McpWemikaTools.isAllowedPrivateCallbackUrl("http://user:pass@127.0.0.1:41234/hook"))

        // Multi-record DNS must reject when any resolved address is non-private or empty.
        assertFalse(
            McpWemikaTools.isAllowedPrivateCallbackUrl("http://dual.example:41234/cb") {
                listOf(ipv4(127, 0, 0, 1), ipv4(8, 8, 8, 8))
            },
        )
        assertFalse(
            McpWemikaTools.isAllowedPrivateCallbackUrl("http://empty.example:41234/cb") { emptyList() },
        )
        assertTrue(
            McpWemikaTools.isAllowedPrivateCallbackUrl("http://lan.example:41234/cb") {
                listOf(ipv4(192, 168, 1, 10), ipv4(100, 64, 1, 2))
            },
        )
    }

    private fun fakeDns(resolve: (String) -> List<InetAddress>): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = resolve(hostname)
    }

    @Test
    fun privateCallbackDnsRejectsDnsRebindingMixedAndIpv6MappedPublicAtConnectTime() {
        val allowedDns = McpWemikaTools.privateCallbackDns(
            fakeDns { listOf(ipv4(127, 0, 0, 1), ipv4(100, 64, 2, 3), ipv6MappedIpv4(10, 0, 0, 2)) },
        )
        assertEquals(3, allowedDns.lookup("botstudio.local").size)

        val badCases = listOf(
            emptyList(),
            listOf(ipv4(8, 8, 8, 8)),
            listOf(ipv4(169, 254, 169, 254)),
            listOf(ipv4(127, 0, 0, 1), ipv4(8, 8, 8, 8)),
            listOf(ipv6MappedIpv4(8, 8, 8, 8)),
            listOf(ipv6MappedIpv4(169, 254, 169, 254)),
        )
        badCases.forEach { addrs ->
            val dns = McpWemikaTools.privateCallbackDns(fakeDns { addrs })
            try {
                dns.lookup("rebind.example")
                fail("Expected UnknownHostException for $addrs")
            } catch (_: UnknownHostException) {
                // Expected rejection
            }
        }
    }

    @Test
    fun callbackHttpConfigBlocksDnsRebindingAndDisablesRedirects() {
        val primary = MockWebServer()
        val redirectTarget = MockWebServer()
        primary.start()
        redirectTarget.start()
        try {
            // 1. DNS rebinding: allowed during registration, rebound to metadata IP during connect.
            var rebound = false
            val dynamicResolve: (String) -> List<InetAddress> = {
                if (!rebound) listOf(ipv4(127, 0, 0, 1)) else listOf(ipv4(169, 254, 169, 254))
            }
            val url = "http://rebind.test:${primary.port}/v1/mika/callback"
            assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl(url, dynamicResolve))

            rebound = true
            val client = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(McpWemikaTools.privateCallbackDns(fakeDns(dynamicResolve)))
                .build()
            try {
                client.newCall(Request.Builder().url(url).build()).execute().close()
                fail("Expected UnknownHostException when host rebinds to non-private IP")
            } catch (_: UnknownHostException) {
                // Expected connection-time block
            }
            assertEquals(0, primary.requestCount)

            // 2. HTTP 302 redirect must NOT be followed.
            rebound = false
            primary.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", redirectTarget.url("/leaked").toString()),
            )
            client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                assertEquals(302, resp.code)
            }
            assertEquals(1, primary.requestCount)
            assertEquals(0, redirectTarget.requestCount)
        } finally {
            primary.shutdown()
            redirectTarget.shutdown()
        }
    }
}
