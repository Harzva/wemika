package com.wangzan101.mika.core.mcp

import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Thread-safe bounded event ring buffer for WeMika -> Bot Studio live sync.
 * Implements [WemikaEventSink] so every CRM, customer-service, takeover, and
 * Moments archive action becomes immediately pollable over the authenticated
 * MCP channel without opening extra ports.
 */
class WemikaEventHub(
    private val maxEvents: Int = 200,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Event(
        val seq: Long,
        val tsMs: Long,
        val type: String,
        val target: String,
        val payload: Map<String, String>,
    )

    private val lock = Any()
    private val ring = ArrayDeque<Event>(maxEvents.coerceAtLeast(16))
    private var nextSeq: Long = 0L
    private val seqFlow = MutableStateFlow(0L)

    fun latestSeq(): Long = synchronized(lock) { nextSeq }

    fun append(type: String, target: String, payload: Map<String, String> = emptyMap()) {
        val cleanType = type.trim().take(80).ifEmpty { "event" }
        val cleanTarget = target.trim().take(160)
        val cleanPayload = payload.entries.take(16).associate { (k, v) ->
            k.trim().take(64) to v.take(512)
        }
        val seq = synchronized(lock) {
            nextSeq += 1L
            val ev = Event(nextSeq, clock(), cleanType, cleanTarget, cleanPayload)
            if (ring.size >= maxEvents) ring.removeFirst()
            ring.addLast(ev)
            nextSeq
        }
        seqFlow.value = seq
    }

    fun snapshotSince(sinceSeq: Long, limit: Int): Pair<Long, List<Event>> = synchronized(lock) {
        val boundedLimit = limit.coerceIn(1, 100)
        val items = ring.filter { it.seq > sinceSeq }.take(boundedLimit)
        nextSeq to items
    }

    suspend fun poll(sinceSeq: Long, limit: Int = 30, waitSeconds: Int = 0): JsonObject {
        val clampedSince = sinceSeq.coerceAtLeast(0L)
        val clampedLimit = limit.coerceIn(1, 100)
        val clampedWait = waitSeconds.coerceIn(0, MAX_WAIT_S)
        var (latest, events) = snapshotSince(clampedSince, clampedLimit)
        if (events.isEmpty() && clampedWait > 0) {
            withTimeoutOrNull(clampedWait * 1_000L) {
                seqFlow.first { it > clampedSince }
            }
            val refreshed = snapshotSince(clampedSince, clampedLimit)
            latest = refreshed.first
            events = refreshed.second
        }
        val nextCursor = events.lastOrNull()?.seq ?: latest.coerceAtLeast(clampedSince)
        return buildJsonObject {
            put("ok", true)
            put("since_seq", clampedSince)
            put("latest_seq", latest)
            put("next_seq", nextCursor)
            put("count", events.size)
            putJsonArray("events") {
                events.forEach { ev ->
                    add(buildJsonObject {
                        put("seq", ev.seq)
                        put("ts_ms", ev.tsMs)
                        put("type", ev.type)
                        put("target", ev.target)
                        putJsonObject("payload") {
                            ev.payload.forEach { (k, v) -> put(k, v) }
                        }
                    })
                }
            }
        }
    }

    companion object {
        const val MAX_WAIT_S = 25
    }
}

/**
 * Read-only PhoneBot node network & concurrency metadata injected by the host app.
 * Never holds tokens, keys, or credentials.
 */
data class WemikaNodeMetadata(
    val lanEnabled: Boolean = false,
    val usbEnabled: Boolean = false,
    val mcpPort: Int = 0,
    val lanAddresses: List<String> = emptyList(),
    val lanUrls: List<String> = emptyList(),
    val relayPaired: Boolean = false,
    val relayEnabled: Boolean = false,
    val relayState: String = "off",
    val parallelMaxSeats: Int = 1,
    val taskCapacity: Int = 1,
)

/**
 * Read-only runtime and PhoneBot node capability snapshot returned by `wemika_status`.
 * Contains strictly non-secret metadata — never tokens, passwords, or relay credentials.
 */
data class WemikaStatusSnapshot(
    val flavor: String = "wemika",
    val packageName: String = "",
    val sdkInt: Int = 0,
    val supportsNativeVirtualDisplay: Boolean = false,
    val pollingStatus: String = "stopped",
    val crmContactCount: Int = 0,
    val autoReplyEnabledCount: Int = 0,
    val momentsArchiveContacts: Int = 0,
    val latestEventSeq: Long = 0L,
    val lanEnabled: Boolean = false,
    val usbEnabled: Boolean = false,
    val mcpPort: Int = 0,
    val lanAddresses: List<String> = emptyList(),
    val lanUrls: List<String> = emptyList(),
    val relayPaired: Boolean = false,
    val relayEnabled: Boolean = false,
    val relayState: String = "off",
    val parallelMaxSeats: Int = 1,
    val taskCapacity: Int = 1,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("ok", true)
        put("flavor", flavor)
        put("package_name", packageName)
        put("sdk_int", sdkInt)
        put("supports_native_virtual_display", supportsNativeVirtualDisplay)
        put("polling_status", pollingStatus)
        put("crm_contact_count", crmContactCount)
        put("auto_reply_enabled_count", autoReplyEnabledCount)
        put("moments_archive_contacts", momentsArchiveContacts)
        put("latest_event_seq", latestEventSeq)
        put("lan_enabled", lanEnabled)
        put("usb_enabled", usbEnabled)
        put("mcp_port", mcpPort)
        putJsonArray("lan_addresses") { lanAddresses.forEach { add(it) } }
        putJsonArray("lan_urls") { lanUrls.forEach { add(it) } }
        put("relay_paired", relayPaired)
        put("relay_enabled", relayEnabled)
        put("relay_state", relayState)
        put("parallel_max_seats", parallelMaxSeats)
        put("task_capacity", taskCapacity)
    }
}

/** Platform-neutral bridge port injected by WeMika app into MCP. */
interface WemikaBridgePort {
    fun statusSnapshot(): WemikaStatusSnapshot? = null
    fun status(): JsonObject = statusSnapshot()?.toJson() ?: buildJsonObject {
        put("ok", true)
        put("flavor", "wemika")
    }
    fun crmSummary(query: String?, limit: Int, includeAnalysis: Boolean): JsonObject
    fun crmEnroll(
        target: String,
        stage: String?,
        note: String?,
        followUp: String?,
        dealValue: Double?,
        alias: String?,
    ): JsonObject
    fun crmControl(action: String, target: String?, reason: String?, followUp: String?): JsonObject
    fun momentsReview(contact: String?): JsonObject
    suspend fun pollEvents(sinceSeq: Long, limit: Int, waitSeconds: Int): JsonObject
    fun setCallback(url: String?, token: String?): JsonObject = buildJsonObject {
        put("ok", false); put("error", "callback_unsupported")
    }
}

/** WeMika structured MCP tools for direct Bot Studio <-> phone CRM/WeChat/event linkage. */
class McpWemikaTools(private val port: WemikaBridgePort) {
    val tools: List<McpTaskTools.Tool> = listOf(
        McpTaskTools.Tool(
            STATUS,
            "Read WeMika phone runtime diagnostics and PhoneBot node capabilities: package name, LAN/USB/relay network state, reachable LAN URLs, virtual display seat concurrency, task capacity, CRM counts, polling status, Moments archive contacts, and event cursor.",
            schema(required = emptyList()) {},
            readOnly = true,
        ),
        McpTaskTools.Tool(
            CRM_SUMMARY,
            "List or search WeMika CRM contacts, stages, notes, reminders, takeover state, and optional 15-dimension analysis.",
            schema(required = emptyList()) {
                putJsonObject("query") { put("type", "string"); put("description", "Optional contact name/alias filter.") }
                putJsonObject("limit") { put("type", "integer"); put("minimum", 1); put("maximum", 100) }
                putJsonObject("include_analysis") { put("type", "boolean"); put("description", "Include 15-dimension analysis for matched contact.") }
            },
            readOnly = true,
        ),
        McpTaskTools.Tool(
            CRM_ENROLL,
            "Enroll or update a WeChat contact in WeMika local CRM.",
            schema(required = listOf("target")) {
                putJsonObject("target") { put("type", "string"); put("description", "Contact display name, remark, or alias.") }
                putJsonObject("stage") { put("type", "string"); put("description", "CRM stage, e.g. 新线索, 沟通中, 已报价, 已成交.") }
                putJsonObject("note") { put("type", "string"); put("description", "CRM note (max 2000 chars).") }
                putJsonObject("follow_up") { put("type", "string"); put("description", "Beijing time YYYY-MM-DDTHH:MM.") }
                putJsonObject("deal_value") { put("type", "number") }
                putJsonObject("alias") { put("type", "string") }
            },
            readOnly = false,
        ),
        McpTaskTools.Tool(
            CRM_CONTROL,
            "Control WeMika CRM takeover/resume or reminders (actions: takeover, resume, list_reminders, complete_reminder, reschedule_reminder).",
            schema(required = listOf("action")) {
                putJsonObject("action") {
                    put("type", "string")
                    putJsonArray("enum") {
                        listOf("takeover", "resume", "list_reminders", "complete_reminder", "reschedule_reminder").forEach { add(it) }
                    }
                }
                putJsonObject("target") { put("type", "string") }
                putJsonObject("reason") { put("type", "string") }
                putJsonObject("follow_up") { put("type", "string") }
            },
            readOnly = false,
        ),
        McpTaskTools.Tool(
            MOMENTS_REVIEW,
            "Inspect WeMika archived WeChat Moments for a contact, or list archived contacts when contact is omitted.",
            schema(required = emptyList()) {
                putJsonObject("contact") { put("type", "string"); put("description", "Contact label to inspect; omit to list archived contacts.") }
            },
            readOnly = true,
        ),
        McpTaskTools.Tool(
            EVENTS_POLL,
            "Poll or long-poll WeMika live events (CRM updates, WeChat drafts, takeover alerts, Moments archives, task feedback) since a sequence cursor.",
            schema(required = emptyList()) {
                putJsonObject("since_seq") { put("type", "integer"); put("minimum", 0) }
                putJsonObject("limit") { put("type", "integer"); put("minimum", 1); put("maximum", 100) }
                putJsonObject("wait_s") { put("type", "integer"); put("minimum", 0); put("maximum", WemikaEventHub.MAX_WAIT_S) }
            },
            readOnly = true,
        ),
        McpTaskTools.Tool(
            SET_CALLBACK,
            "Register or clear a loopback/private-network Bot Studio callback URL so WeMika pushes task completion feedback immediately when tasks finish.",
            schema(required = emptyList()) {
                putJsonObject("url") { put("type", "string"); put("description", "Loopback or private-network HTTP(S) callback URL; omit or empty to clear.") }
                putJsonObject("token") { put("type", "string"); put("description", "Optional Bearer token sent in Authorization header.") }
            },
            readOnly = false,
        ),
    )

    fun has(name: String): Boolean = tools.any { it.name == name }

    suspend fun call(name: String, args: JsonObject): JsonObject = try {
        when (name) {
            STATUS -> port.statusSnapshot()?.toJson() ?: port.status()
            CRM_SUMMARY -> port.crmSummary(
                query = optString(args, "query"),
                limit = optInt(args, "limit") ?: 30,
                includeAnalysis = optBool(args, "include_analysis") ?: false,
            )
            CRM_ENROLL -> {
                val target = optString(args, "target")?.trim().orEmpty()
                if (target.isEmpty()) throw McpTaskTools.ToolError("target is required")
                port.crmEnroll(
                    target = target,
                    stage = optString(args, "stage"),
                    note = optString(args, "note"),
                    followUp = optString(args, "follow_up"),
                    dealValue = optDouble(args, "deal_value"),
                    alias = optString(args, "alias"),
                )
            }
            CRM_CONTROL -> {
                val action = optString(args, "action")?.trim().orEmpty()
                if (action.isEmpty()) throw McpTaskTools.ToolError("action is required")
                port.crmControl(
                    action = action,
                    target = optString(args, "target"),
                    reason = optString(args, "reason"),
                    followUp = optString(args, "follow_up"),
                )
            }
            MOMENTS_REVIEW -> port.momentsReview(optString(args, "contact"))
            EVENTS_POLL -> port.pollEvents(
                sinceSeq = optLong(args, "since_seq") ?: 0L,
                limit = optInt(args, "limit") ?: 30,
                waitSeconds = optInt(args, "wait_s") ?: 0,
            )
            SET_CALLBACK -> {
                val url = optString(args, "url")?.trim()?.takeIf(String::isNotEmpty)
                val token = optString(args, "token")?.trim()?.takeIf(String::isNotEmpty)
                if (url != null && !isAllowedPrivateCallbackUrl(url)) {
                    throw McpTaskTools.ToolError("Callback URL must use http(s) on loopback or a private network host.")
                }
                port.setCallback(url, token)
            }
            else -> throw McpTaskTools.ToolError("Unknown tool: $name")
        }
    } catch (e: McpTaskTools.ToolError) {
        throw e
    } catch (e: Exception) {
        throw McpTaskTools.ToolError(e.message ?: e::class.simpleName.orEmpty())
    }

    private fun optString(args: JsonObject, key: String): String? = when (val v = args[key]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (v.isString) v.content else throw McpTaskTools.ToolError("$key must be a string")
        else -> throw McpTaskTools.ToolError("$key must be a string")
    }

    private fun optInt(args: JsonObject, key: String): Int? = when (val v = args[key]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (v.isString) throw McpTaskTools.ToolError("$key must be an integer")
            else v.intOrNull ?: v.contentOrNull?.toDoubleOrNull()?.takeIf { it % 1.0 == 0.0 && it in -1e9..1e9 }?.toInt()
                ?: throw McpTaskTools.ToolError("$key must be an integer")
        else -> throw McpTaskTools.ToolError("$key must be an integer")
    }

    private fun optLong(args: JsonObject, key: String): Long? = when (val v = args[key]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (v.isString) throw McpTaskTools.ToolError("$key must be an integer")
            else v.longOrNull ?: v.contentOrNull?.toDoubleOrNull()?.takeIf { it % 1.0 == 0.0 }?.toLong()
                ?: throw McpTaskTools.ToolError("$key must be an integer")
        else -> throw McpTaskTools.ToolError("$key must be an integer")
    }

    private fun optDouble(args: JsonObject, key: String): Double? = when (val v = args[key]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (v.isString) throw McpTaskTools.ToolError("$key must be a number")
            else v.doubleOrNull ?: throw McpTaskTools.ToolError("$key must be a number")
        else -> throw McpTaskTools.ToolError("$key must be a number")
    }

    private fun optBool(args: JsonObject, key: String): Boolean? = when (val v = args[key]) {
        null, JsonNull -> null
        is JsonPrimitive -> v.booleanOrNull ?: throw McpTaskTools.ToolError("$key must be a boolean")
        else -> throw McpTaskTools.ToolError("$key must be a boolean")
    }

    companion object {
        const val STATUS = "wemika_status"
        const val CRM_SUMMARY = "wemika_crm_summary"
        const val CRM_ENROLL = "wemika_crm_enroll"
        const val CRM_CONTROL = "wemika_crm_control"
        const val MOMENTS_REVIEW = "wemika_moments_review"
        const val EVENTS_POLL = "wemika_events_poll"
        const val SET_CALLBACK = "wemika_set_callback"

        fun isAllowedPrivateCallbackAddress(addr: InetAddress): Boolean {
            if (addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isLinkLocalAddress) return false
            val raw = addr.address
            val ipv4 = when {
                raw.size == 4 -> raw
                raw.size == 16 && isIpv4MappedIpv6(raw) -> raw.copyOfRange(12, 16)
                else -> null
            }
            if (ipv4 != null) {
                return isAllowedPrivateIpv4(ipv4)
            }
            if (raw.size == 16) {
                if (addr.isLoopbackAddress) return true
                // IPv6 Unique Local Address (fc00::/7, including Tailscale fd7a:115c:a1e0::/48)
                val b0 = raw[0].toInt() and 0xFF
                return (b0 and 0xFE) == 0xFC
            }
            return false
        }

        fun isAllowedPrivateCallbackUrl(
            rawUrl: String,
            resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
        ): Boolean = runCatching {
            val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return false
            if (parsed.scheme != "http" && parsed.scheme != "https") return false
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
            val host = parsed.host
            if (host.isEmpty()) return false
            val addresses = resolve(host)
            addresses.isNotEmpty() && addresses.all(::isAllowedPrivateCallbackAddress)
        }.getOrDefault(false)

        /**
         * Connection-time OkHttp [Dns] guard that re-validates every resolved address
         * against [isAllowedPrivateCallbackAddress], eliminating registration-to-connect
         * DNS rebinding TOCTOU windows.
         */
        fun privateCallbackDns(delegate: Dns = Dns.SYSTEM): Dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = delegate.lookup(hostname)
                if (addresses.isEmpty()) {
                    throw UnknownHostException("No addresses resolved for callback host: $hostname")
                }
                val disallowed = addresses.firstOrNull { !isAllowedPrivateCallbackAddress(it) }
                if (disallowed != null) {
                    throw UnknownHostException(
                        "Blocked non-private callback host $hostname (${disallowed.hostAddress ?: "unknown"})",
                    )
                }
                return addresses
            }
        }

        private fun isIpv4MappedIpv6(bytes: ByteArray): Boolean {
            if (bytes.size != 16) return false
            for (i in 0 until 10) {
                if (bytes[i].toInt() != 0) return false
            }
            return (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF
        }

        private fun isAllowedPrivateIpv4(bytes: ByteArray): Boolean {
            if (bytes.size != 4) return false
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            return when {
                b0 == 127 -> true                     // 127.0.0.0/8 loopback
                b0 == 10 -> true                      // 10.0.0.0/8 RFC 1918
                b0 == 172 && b1 in 16..31 -> true     // 172.16.0.0/12 RFC 1918
                b0 == 192 && b1 == 168 -> true        // 192.168.0.0/16 RFC 1918
                b0 == 100 && b1 in 64..127 -> true    // 100.64.0.0/10 Tailscale / CGNAT
                else -> false
            }
        }

        private fun schema(required: List<String>, props: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
            put("type", "object")
            putJsonObject("properties", props)
            putJsonArray("required") { required.forEach { add(it) } }
            put("additionalProperties", false)
        }
    }
}
