package com.wangzan101.mika.botstudio

import com.wangzan101.mika.core.remote.RemoteEndpoints
import com.wangzan101.mika.core.remote.RemoteTask
import com.wangzan101.mika.core.remote.RemoteTasks
import com.wangzan101.mika.core.remote.StartOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ReverseMcpBridgeTest {
    private class StubRemoteTasks : RemoteTasks {
        private val items = LinkedHashMap<String, RemoteTask>()
        var lastScopeOwner: String? = null

        override fun scope(owner: String): RemoteTasks {
            lastScopeOwner = owner
            return this
        }

        override fun start(goal: String, conversation: String?, requestId: String?, attachments: List<String>): StartOutcome {
            val task = RemoteTask(
                id = "t_${items.size + 1}",
                conversation = conversation ?: "c_1",
                goal = goal,
                createdAtMs = 1000L,
                state = null,
                owner = lastScopeOwner,
            )
            items[task.id] = task
            return StartOutcome.Started(task)
        }

        override fun get(id: String): RemoteTask? = items[id]
        override fun list(limit: Int): List<RemoteTask> = items.values.toList().takeLast(limit).asReversed()
        override fun answer(id: String, text: String): Boolean = false
        override fun steer(id: String, text: String): String? = null
        override fun cancel(id: String): Boolean = items.remove(id) != null
    }

    @Test
    fun dispatchesToolsListAndToolsCallToRemoteEndpointsOnDispatchersIo() = runBlocking {
        val tasks = StubRemoteTasks()
        val endpoints = RemoteEndpoints(tasks, serverVersion = "0.1.52")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val emitted = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val responseSignal = CompletableDeferred<ReverseMcpResponsePayload>()

        val bridge = ReverseMcpBridge(
            sendFrame = { stream, type, payload, _ ->
                emitted.add(type to payload)
                if (type == "rpc.response") {
                    responseSignal.complete(JarvisProtocol.decodePayload(payload))
                }
                true
            },
            endpointHandler = { req -> endpoints.handle(req, deviceAccess = true, historyAccess = false) },
            scope = scope,
            isEnabled = { true },
        )
        try {
            val rpcRequest = JarvisEnvelope(
                stream = JarvisProtocol.STREAM_REVERSE_MCP,
                priority = JarvisProtocol.PRIORITY_P2,
                type = "rpc.request",
                payload = buildJsonObject {
                    put("rpc_id", "rpc-1")
                    put("x_hop_limit", 1)
                    putJsonObject("headers") {
                        put("x-hop-limit", "1")
                        put("content-type", "application/json")
                        put("accept", "application/json")
                    }
                    putJsonObject("jsonrpc") {
                        put("jsonrpc", "2.0")
                        put("id", 7)
                        put("method", "tools/list")
                        putJsonObject("params") {}
                    }
                },
            )

            bridge.handleEnvelope(rpcRequest)
            val res = withTimeout(5_000L) { responseSignal.await() }
            assertEquals("rpc-1", res.rpc_id)
            assertEquals(1, res.x_hop_limit)
            assertEquals("7", (res.jsonrpc["id"] as JsonPrimitive).content)
            val result = res.jsonrpc["result"] as JsonObject
            val tools = result["tools"] as JsonArray
            assertTrue("Expected tools from RemoteEndpoints/McpRpc", tools.isNotEmpty())
            assertEquals("jarvis_reverse_mcp", tasks.lastScopeOwner)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun rejectsExhaustedHopLimitAndFromReverseMcpFlagsWithoutInvokingEndpoint() = runBlocking {
        var handlerInvoked = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val emitted = CopyOnWriteArrayList<ReverseMcpResponsePayload>()
        val bridge = ReverseMcpBridge(
            sendFrame = { _, type, payload, _ ->
                if (type == "rpc.response") {
                    emitted.add(JarvisProtocol.decodePayload(payload))
                }
                true
            },
            endpointHandler = {
                handlerInvoked = true
                error("Should not execute rejected request")
            },
            scope = scope,
            isEnabled = { true },
        )
        try {
            val exhaustedHop = JarvisEnvelope(
                stream = JarvisProtocol.STREAM_REVERSE_MCP,
                priority = JarvisProtocol.PRIORITY_P2,
                type = "rpc.request",
                payload = buildJsonObject {
                    put("rpc_id", "rpc-hop-0")
                    put("x_hop_limit", 0)
                    putJsonObject("headers") { put("x-hop-limit", "0") }
                    putJsonObject("jsonrpc") {
                        put("jsonrpc", "2.0")
                        put("id", 1)
                        put("method", "tools/list")
                    }
                },
            )
            bridge.handleEnvelope(exhaustedHop)

            val reentrantFlag = JarvisEnvelope(
                stream = JarvisProtocol.STREAM_REVERSE_MCP,
                priority = JarvisProtocol.PRIORITY_P2,
                type = "rpc.request",
                payload = buildJsonObject {
                    put("rpc_id", "rpc-reentrant")
                    put("x_hop_limit", 1)
                    put("from_reverse_mcp", true)
                    putJsonObject("jsonrpc") {
                        put("jsonrpc", "2.0")
                        put("id", 2)
                        put("method", "tools/list")
                    }
                },
            )
            bridge.handleEnvelope(reentrantFlag)

            assertFalse(handlerInvoked)
            assertEquals(2, emitted.size)
            assertNotNull(emitted[0].jsonrpc["error"])
            assertNotNull(emitted[1].jsonrpc["error"])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun slowReverseMcpCallRunsOffCallerThreadAndSetsReentrancyGuard() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val enteredHandler = CountDownLatch(1)
        val releaseHandler = CountDownLatch(1)
        val reentrancyObserved = CompletableDeferred<Boolean>()
        val responseDone = CompletableDeferred<ReverseMcpResponsePayload>()

        val bridge = ReverseMcpBridge(
            sendFrame = { _, type, payload, _ ->
                if (type == "rpc.response") {
                    responseDone.complete(JarvisProtocol.decodePayload(payload))
                }
                true
            },
            endpointHandler = {
                reentrancyObserved.complete(ReverseMcpBridge.isReentrancyActiveSync())
                enteredHandler.countDown()
                releaseHandler.await(3, TimeUnit.SECONDS)
                com.wangzan101.mika.core.remote.HttpResponse.json(
                    200,
                    """{"jsonrpc":"2.0","id":9,"result":{"ok":true}}""",
                )
            },
            scope = scope,
            isEnabled = { true },
        )
        try {
            val req = JarvisEnvelope(
                stream = JarvisProtocol.STREAM_REVERSE_MCP,
                priority = JarvisProtocol.PRIORITY_P2,
                type = "rpc.request",
                payload = buildJsonObject {
                    put("rpc_id", "rpc-slow")
                    put("x_hop_limit", 1)
                    putJsonObject("jsonrpc") {
                        put("jsonrpc", "2.0")
                        put("id", 9)
                        put("method", "ping")
                    }
                },
            )
            // handleEnvelope MUST return immediately without blocking on releaseHandler.
            bridge.handleEnvelope(req)
            assertTrue(enteredHandler.await(3, TimeUnit.SECONDS))
            assertTrue(reentrancyObserved.await())
            releaseHandler.countDown()
            val res = withTimeout(5_000L) { responseDone.await() }
            assertEquals("rpc-slow", res.rpc_id)
        } finally {
            releaseHandler.countDown()
            scope.cancel()
        }
    }

    @Test
    fun failClosedByDefaultRejectsRpcWithMinus32003AndBlocksCallbacks() {
        var handlerInvoked = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val emitted = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val bridge = ReverseMcpBridge(
            sendFrame = { _, type, payload, _ ->
                emitted.add(type to payload)
                true
            },
            endpointHandler = {
                handlerInvoked = true
                error("Endpoint must never execute when ReverseMcpBridge is disabled")
            },
            scope = scope,
        )
        try {
            val req = JarvisEnvelope(
                stream = JarvisProtocol.STREAM_REVERSE_MCP,
                priority = JarvisProtocol.PRIORITY_P2,
                type = "rpc.request",
                payload = buildJsonObject {
                    put("rpc_id", "rpc-blocked")
                    put("x_hop_limit", 1)
                    putJsonObject("jsonrpc") {
                        put("jsonrpc", "2.0")
                        put("id", 42)
                        put("method", "tools/list")
                    }
                },
            )
            bridge.handleEnvelope(req)

            assertFalse(handlerInvoked)
            assertEquals(1, emitted.size)
            assertEquals("rpc.response", emitted[0].first)
            val res = JarvisProtocol.decodePayload<ReverseMcpResponsePayload>(emitted[0].second)
            assertEquals("rpc-blocked", res.rpc_id)
            val errObj = res.jsonrpc["error"] as JsonObject
            assertEquals("-32003", (errObj["code"] as JsonPrimitive).content)
            assertTrue((errObj["message"] as JsonPrimitive).content.contains("REVERSE_MCP_ROLE_FORBIDDEN"))

            val callbackSent = bridge.emitCallback(ReverseMcpCallbackPayload(task_id = "t1", status = "done"))
            assertFalse(callbackSent)
            assertEquals(1, emitted.size)
        } finally {
            scope.cancel()
        }
    }
}
