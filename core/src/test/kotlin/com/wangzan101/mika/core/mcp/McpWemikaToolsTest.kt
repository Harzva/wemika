package com.wangzan101.mika.core.mcp

import com.wangzan101.mika.core.remote.HttpRequest
import com.wangzan101.mika.core.remote.RemoteEndpoints
import com.wangzan101.mika.core.remote.RemoteTaskService
import java.net.InetAddress
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
    fun setCallbackAllowsLoopbackAndPrivateHostsAndRejectsPublicUrls() = runBlocking {
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("http://127.0.0.1:41234/v1/mika/callback"))
        assertTrue(McpWemikaTools.isAllowedPrivateCallbackUrl("http://100.64.1.2:41234/v1/mika/callback"))
        assertTrue(!McpWemikaTools.isAllowedPrivateCallbackUrl("https://8.8.8.8/hook"))
        assertTrue(!McpWemikaTools.isAllowedPrivateCallbackUrl("ftp://127.0.0.1/hook"))
    }
}
