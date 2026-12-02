package com.wangzan101.mika.botstudio

import com.wangzan101.mika.core.mcp.McpRpc
import com.wangzan101.mika.core.remote.HttpRequest
import com.wangzan101.mika.core.remote.HttpResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * `Stream C` Reverse-MCP bridge over `/v1/jarvis/ws`.
 *
 * - Executes incoming `rpc.request` on [Dispatchers.IO] so blocking `McpRpc` calls (e.g. `mika_wait_task`)
 *   never stall OkHttp's WebSocket reader or `P0` heartbeats.
 * - Enforces `x_hop_limit >= 1`, rejects `from_reverse_mcp == true`, and blocks re-entrant calls back into
 *   `PersonalSessionPort` via [isReentrancyActive].
 * - Preserves `McpRuntime` LAN/USB (`8765`/`8766`) and `mika-phone-tools` compatibility unchanged.
 */
class ReverseMcpBridge(
    private val sendFrame: (stream: String, type: String, payload: JsonObject, priority: Int) -> Boolean,
    private val endpointHandler: (HttpRequest) -> HttpResponse,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    maxConcurrentCalls: Int = MAX_CONCURRENT_CALLS,
    private val isEnabled: () -> Boolean = { false },
) {
    private val concurrencySlots = Semaphore(maxConcurrentCalls)
    private val inFlightJobs = ConcurrentHashMap<String, Job>()

    internal class ReverseMcpContext : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ReverseMcpContext>
    }

    fun handleEnvelope(envelope: JarvisEnvelope) {
        if (envelope.stream != JarvisProtocol.STREAM_REVERSE_MCP) return
        if (envelope.type != "rpc.request") return

        val rawPayload = envelope.payload
        val reqPayload = runCatching {
            JarvisProtocol.decodePayload<ReverseMcpRequestPayload>(rawPayload)
        }.getOrNull() ?: return

        val rpcId = reqPayload.rpc_id.trim()
        if (rpcId.isEmpty()) return

        val rawJsonRpc = reqPayload.jsonrpc
        val jsonRpcId = rawJsonRpc?.get("id")

        if (!isEnabled()) {
            emitErrorResponse(
                rpcId = rpcId,
                jsonRpcId = jsonRpcId,
                code = ERROR_ROLE_FORBIDDEN,
                message = "REVERSE_MCP_ROLE_FORBIDDEN: PhoneBot mode is disabled on this device",
            )
            return
        }

        val rejection = validateRequest(rawPayload, reqPayload)
        if (rejection != null) {
            emitErrorResponse(rpcId, jsonRpcId, -32600, rejection)
            return
        }

        val jsonRpc = rawJsonRpc ?: run {
            emitErrorResponse(rpcId, null, McpRpc.INVALID_REQUEST, "Missing jsonrpc object")
            return
        }

        if (!concurrencySlots.tryAcquire()) {
            emitErrorResponse(rpcId, jsonRpcId, -32029, "Reverse-MCP concurrency limit reached")
            return
        }

        val job = scope.launch(Dispatchers.IO) {
            try {
                val responseObj = executeOnIo(jsonRpc, reqPayload.headers)
                if (!isEnabled()) return@launch
                val outPayload = JarvisProtocol.encodePayload(
                    ReverseMcpResponsePayload(
                        rpc_id = rpcId,
                        x_hop_limit = 1,
                        jsonrpc = responseObj,
                    ),
                )
                sendFrame(
                    JarvisProtocol.STREAM_REVERSE_MCP,
                    "rpc.response",
                    outPayload,
                    JarvisProtocol.PRIORITY_P2,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (isEnabled()) {
                    emitErrorResponse(
                        rpcId = rpcId,
                        jsonRpcId = jsonRpcId,
                        code = -32000,
                        message = e.message ?: "Reverse-MCP execution failed",
                    )
                }
            } finally {
                inFlightJobs.remove(rpcId)
                concurrencySlots.release()
            }
        }
        inFlightJobs[rpcId] = job
    }

    fun emitCallback(callback: ReverseMcpCallbackPayload): Boolean {
        if (!isEnabled()) return false
        if (callback.task_id.isBlank()) return false
        return sendFrame(
            JarvisProtocol.STREAM_REVERSE_MCP,
            "rpc.callback",
            JarvisProtocol.encodePayload(callback),
            JarvisProtocol.PRIORITY_P2,
        )
    }

    fun cancelAll() {
        inFlightJobs.values.forEach { it.cancel() }
        inFlightJobs.clear()
    }

    private suspend fun executeOnIo(
        jsonRpc: JsonObject,
        incomingHeaders: Map<String, String>,
    ): JsonObject = withContext(Dispatchers.IO + ReverseMcpContext()) {
        val normalizedHeaders = LinkedHashMap<String, String>()
        incomingHeaders.forEach { (k, v) ->
            normalizedHeaders[k.lowercase()] = v
        }
        normalizedHeaders.putIfAbsent("content-type", "application/json")
        normalizedHeaders.putIfAbsent("accept", "application/json")
        normalizedHeaders["x-hop-limit"] = "1"

        val bodyBytes = JarvisProtocol.encode(jsonRpc).toByteArray(Charsets.UTF_8)
        val req = HttpRequest(
            method = "POST",
            path = McpRpc.PATH,
            headers = normalizedHeaders,
            body = bodyBytes,
            remote = SYNTHETIC_REMOTE,
            source = "jarvis-reverse-mcp",
        ).ownedBy(REVERSE_MCP_OWNER)

        val previousFlag = reentrancyThreadLocal.get() == true
        reentrancyThreadLocal.set(true)
        val httpResponse = try {
            endpointHandler(req)
        } finally {
            if (previousFlag) reentrancyThreadLocal.set(true) else reentrancyThreadLocal.remove()
        }

        val parsed = runCatching {
            JarvisProtocol.json.parseToJsonElement(httpResponse.body.toString(Charsets.UTF_8)) as? JsonObject
        }.getOrNull()

        if (parsed != null && (parsed.containsKey("result") || parsed.containsKey("error"))) {
            parsed
        } else {
            buildJsonRpcError(
                id = jsonRpc["id"],
                code = -32000,
                message = "Reverse-MCP endpoint returned HTTP ${httpResponse.status}",
            )
        }
    }

    private fun validateRequest(
        rawPayload: JsonObject,
        parsed: ReverseMcpRequestPayload,
    ): String? {
        if (parsed.from_reverse_mcp == true) {
            return "REVERSE_MCP_REENTRANT_REJECTED: from_reverse_mcp=true"
        }
        if ((rawPayload["fromReverseMcp"] as? JsonPrimitive)?.booleanOrNull == true) {
            return "REVERSE_MCP_REENTRANT_REJECTED: fromReverseMcp=true"
        }
        for ((k, v) in parsed.headers) {
            if (k.equals("from-reverse-mcp", ignoreCase = true) && v.trim().equals("true", ignoreCase = true)) {
                return "REVERSE_MCP_REENTRANT_REJECTED: header from-reverse-mcp=true"
            }
        }

        val payloadHop = parsed.x_hop_limit
        if (payloadHop != null && payloadHop <= 0) {
            return "REVERSE_MCP_HOP_EXHAUSTED: x_hop_limit=$payloadHop"
        }
        var headerHop: Int? = null
        for ((k, v) in parsed.headers) {
            if (k.equals("x-hop-limit", ignoreCase = true)) {
                val parsedInt = v.trim().toIntOrNull()
                    ?: return "REVERSE_MCP_HOP_INVALID: malformed x-hop-limit"
                if (parsedInt <= 0) {
                    return "REVERSE_MCP_HOP_EXHAUSTED: x-hop-limit=$parsedInt"
                }
                headerHop = parsedInt
            }
        }
        for ((k, v) in rawPayload) {
            if (k.equals("x-hop-limit", ignoreCase = true)) {
                val rawHop = (v as? JsonPrimitive)?.content?.toIntOrNull()
                if (rawHop == null || rawHop <= 0) {
                    return "REVERSE_MCP_HOP_EXHAUSTED: x-hop-limit=$rawHop"
                }
            }
        }
        val effectiveHop = payloadHop ?: headerHop ?: 0
        if (effectiveHop < 1) {
            return "REVERSE_MCP_HOP_EXHAUSTED: missing positive x_hop_limit"
        }

        val rpc = parsed.jsonrpc ?: return "Missing jsonrpc payload"
        if ((rpc["jsonrpc"] as? JsonPrimitive)?.content != "2.0") {
            return "Invalid JSON-RPC version"
        }
        val params = rpc["params"] as? JsonObject
        if (params != null) {
            val paramReentrant = (params["from_reverse_mcp"] as? JsonPrimitive)?.booleanOrNull == true ||
                (params["fromReverseMcp"] as? JsonPrimitive)?.booleanOrNull == true
            if (paramReentrant) {
                return "REVERSE_MCP_REENTRANT_REJECTED: params.from_reverse_mcp=true"
            }
        }
        return null
    }

    private fun emitErrorResponse(
        rpcId: String,
        jsonRpcId: JsonElement?,
        code: Int,
        message: String,
    ) {
        val errPayload = JarvisProtocol.encodePayload(
            ReverseMcpResponsePayload(
                rpc_id = rpcId,
                x_hop_limit = 1,
                jsonrpc = buildJsonRpcError(jsonRpcId, code, message),
            ),
        )
        sendFrame(
            JarvisProtocol.STREAM_REVERSE_MCP,
            "rpc.response",
            errPayload,
            JarvisProtocol.PRIORITY_P2,
        )
    }

    private fun buildJsonRpcError(
        id: JsonElement?,
        code: Int,
        message: String,
    ): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id ?: JsonNull)
        putJsonObject("error") {
            put("code", code)
            put("message", message)
        }
    }

    companion object {
        const val ERROR_ROLE_FORBIDDEN = -32003
        internal const val REVERSE_MCP_OWNER = "jarvis_reverse_mcp"
        private const val MAX_CONCURRENT_CALLS = 8
        private val SYNTHETIC_REMOTE: InetAddress = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
        private val reentrancyThreadLocal = ThreadLocal<Boolean>()

        fun isReentrancyActiveSync(): Boolean = reentrancyThreadLocal.get() == true

        suspend fun isReentrancyActive(): Boolean =
            isReentrancyActiveSync() || coroutineContext[ReverseMcpContext] != null
    }
}
