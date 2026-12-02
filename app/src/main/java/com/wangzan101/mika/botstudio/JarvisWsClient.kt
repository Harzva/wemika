package com.wangzan101.mika.botstudio

import com.wangzan101.mika.core.personal.ConnectionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.net.URI
import java.security.KeyPair
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.random.Random

enum class DisconnectReason {
    UserStopped,
    HeartbeatTimeout,
    AuthorityLost,
    TransportError,
    ServiceClosed,
}

/**
 * OkHttp WebSocket client for `/v1/jarvis/ws` (`Sec-WebSocket-Protocol: openbot.jarvis.v1`,
 * `Authorization: Bearer <deviceToken>`, no Cookie).
 *
 * Features:
 * - SPKI TLS pinning via [PinnedTlsSupport]
 * - 4-tier preemptive priority send queue (`P0` Control/Heartbeat > `P1` A2UI > `P2` AG-UI & Reverse-MCP > `P3` Viewport/Audio)
 * - 5s `control.ping` / 8s silence timeout watchdog -> clears pending mutations (never auto-replays)
 * - `(session_epoch, seq_id)` cursor + `control.hello` / `control.hello_ack` / `control.snapshot_resync`
 * - Option B `ECDH-P256-AES256GCM` E2EE envelope + `priorKey` rotation support alongside Option A plaintext
 */
class JarvisWsClient(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val baseHttp: OkHttpClient = defaultWsHttpClient(),
    private val packageName: String = "com.botstudio.mobile",
    private val defaultMcpPort: Int = 8766,
    private val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val heartbeatTimeoutMs: Long = DEFAULT_HEARTBEAT_TIMEOUT_MS,
    private val enableE2ee: Boolean = true,
    private val encryptHelloWhenServerKeyPresent: Boolean = false,
    private val clock: () -> Long = System::currentTimeMillis,
    private val reconnectDelay: suspend (Long) -> Unit = { delay(it) },
    private val e2eeKeyPairFactory: () -> KeyPair = { E2eeCrypto.generateP256KeyPair() },
    private val reverseMcpStateProvider: (PairingCredentials) -> Boolean = { it.effectivePhoneBotActive },
) {
    interface Listener {
        fun onHelloAck(ack: HelloAckPayload) {}
        fun onSnapshotResync(snapshot: SnapshotResyncPayload) {}
        fun onEnvelope(envelope: JarvisEnvelope) {}
        fun onDisconnected(reason: DisconnectReason, detail: String?) {}
    }

    private data class OutboundFrame(
        val priority: Int,
        val envelope: JarvisEnvelope,
        val encrypt: Boolean,
        val coalesceKey: String? = null,
    )

    private val _connectionState = MutableStateFlow(ConnectionState.Offline)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _sessionEpoch = MutableStateFlow(0L)
    val sessionEpoch: StateFlow<Long> = _sessionEpoch.asStateFlow()

    private val _lastSeqId = MutableStateFlow(0L)
    val lastSeqId: StateFlow<Long> = _lastSeqId.asStateFlow()

    private val listeners = CopyOnWriteArrayList<Listener>()

    private val queueLock = Any()
    private val buckets = Array(4) { ArrayDeque<OutboundFrame>() }
    private val writeSignal = Channel<Unit>(Channel.CONFLATED)
    private val networkChanges = Channel<Unit>(Channel.CONFLATED)

    private val controlLock = Any()
    private var runnerJob: Job? = null
    private var activeSession: Session? = null
    private var activeCredsKey: String? = null
    private var lastCredentials: PairingCredentials? = null
    @Volatile private var reverseMcpStateProviderOverride: ((PairingCredentials) -> Boolean)? = null

    internal fun setReverseMcpStateProvider(provider: (PairingCredentials) -> Boolean) {
        reverseMcpStateProviderOverride = provider
    }

    fun updateCredentials(credentials: PairingCredentials) {
        val key = "${credentials.origin}\n${credentials.deviceId}\n${credentials.bearerToken}"
        synchronized(controlLock) {
            if (activeCredsKey == key) {
                lastCredentials = credentials
            }
        }
    }

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun start(credentials: PairingCredentials) {
        val key = "${credentials.origin}\n${credentials.deviceId}\n${credentials.bearerToken}"
        synchronized(controlLock) {
            if (runnerJob?.isActive == true && activeCredsKey == key) return
            stopLocked(DisconnectReason.UserStopped, resetCursor = false)
            activeCredsKey = key
            lastCredentials = credentials
            if (_sessionEpoch.value == 0L && credentials.sessionEpoch > 0L) {
                _sessionEpoch.value = credentials.sessionEpoch
            }
            runnerJob = scope.launch { runLoop(credentials, key) }
        }
    }

    fun stop(resetCursor: Boolean = false) {
        synchronized(controlLock) {
            stopLocked(DisconnectReason.UserStopped, resetCursor = resetCursor)
        }
    }

    fun networkChanged() {
        synchronized(controlLock) {
            if (activeCredsKey == null) return
            activeSession?.dispose(DisconnectReason.TransportError, "network_changed")
        }
        networkChanges.trySend(Unit)
    }

    fun resetCursor() {
        _sessionEpoch.value = 0L
        _lastSeqId.value = 0L
    }

    fun setCursor(epoch: Long, seqId: Long) {
        if (epoch > 0L) _sessionEpoch.value = epoch
        if (seqId >= 0L) _lastSeqId.value = seqId
    }

    fun sendHello(): Boolean {
        val session = synchronized(controlLock) { activeSession } ?: return false
        if (session.closed) return false
        return session.sendHello()
    }

    fun sendRoleUpdate(phoneBotEnabled: Boolean): Boolean {
        val session = synchronized(controlLock) { activeSession } ?: return false
        if (session.closed) return false
        val payload = ControlRoleUpdatePayload(
            phonebot_enabled = phoneBotEnabled,
            package_name = packageName,
            default_port = defaultMcpPort,
        )
        return enqueue(
            stream = JarvisProtocol.STREAM_CONTROL,
            type = "control.role_update",
            payload = JarvisProtocol.encodePayload(payload),
            priority = JarvisProtocol.PRIORITY_P0,
        )
    }

    fun enqueue(
        stream: String,
        type: String,
        payload: JsonObject = JsonObject(emptyMap()),
        priority: Int = defaultPriorityForStream(stream),
        clientMutationId: String? = null,
        encrypt: Boolean = true,
        coalesceKey: String? = null,
    ): Boolean {
        val clampedPriority = priority.coerceIn(JarvisProtocol.PRIORITY_P0, JarvisProtocol.PRIORITY_P3)
        val env = JarvisEnvelope(
            v = 1,
            stream = stream,
            priority = clampedPriority,
            session_epoch = _sessionEpoch.value.takeIf { it > 0L },
            seq_id = null,
            client_mutation_id = clientMutationId,
            type = type,
            ts = clock(),
            payload = payload,
        )
        val item = OutboundFrame(
            priority = clampedPriority,
            envelope = env,
            encrypt = encrypt,
            coalesceKey = coalesceKey,
        )
        synchronized(queueLock) {
            val session = activeSession
            if (activeCredsKey == null || (session != null && session.closed)) {
                return false
            }
            val bucket = buckets[clampedPriority]
            if (coalesceKey != null) {
                bucket.removeAll { it.coalesceKey == coalesceKey }
                if (clampedPriority == JarvisProtocol.PRIORITY_P3) {
                    var coalescedCount = bucket.count { it.coalesceKey != null }
                    while (coalescedCount >= MAX_P3_QUEUE) {
                        val firstCoalescedIdx = bucket.indexOfFirst { it.coalesceKey != null }
                        if (firstCoalescedIdx < 0) break
                        bucket.removeAt(firstCoalescedIdx)
                        coalescedCount--
                    }
                }
            }
            bucket.addLast(item)
        }
        writeSignal.trySend(Unit)
        return true
    }

    internal fun clearPendingQueue() {
        synchronized(queueLock) {
            for (bucket in buckets) {
                bucket.clear()
            }
        }
    }

    internal fun pendingQueueCounts(): IntArray = synchronized(queueLock) {
        IntArray(4) { buckets[it].size }
    }

    private fun nextQueuedItemLocked(): OutboundFrame? {
        for (p in 0..3) {
            val bucket = buckets[p]
            if (bucket.isNotEmpty()) {
                return bucket.removeFirst()
            }
        }
        return null
    }

    private fun stopLocked(reason: DisconnectReason, resetCursor: Boolean) {
        activeCredsKey = null
        runnerJob?.cancel()
        runnerJob = null
        activeSession?.dispose(reason, "stopped")
        activeSession = null
        clearPendingQueue()
        _connectionState.value = ConnectionState.Offline
        if (resetCursor) {
            _sessionEpoch.value = 0L
            _lastSeqId.value = 0L
        }
        while (networkChanges.tryReceive().isSuccess) {
            // Drain stale network triggers.
        }
    }

    private suspend fun runLoop(credentials: PairingCredentials, key: String) {
        val originUri = URI(credentials.origin)
        val wsUrl = buildWsUrl(originUri)
        val pinnedHttp = PinnedTlsSupport.configureClient(
            baseClient = baseHttp,
            pins = credentials.pins,
            pinnedHost = originUri.host,
        )
        val request = Request.Builder()
            .url(wsUrl)
            .header("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
            .header("Authorization", "Bearer ${credentials.bearerToken}")
            .build()

        var attempts = 0
        while (scope.isActive) {
            val session = Session(credentials, key)
            synchronized(controlLock) {
                if (activeCredsKey != key) return
                activeSession = session
                _connectionState.value = ConnectionState.Connecting
            }
            session.start(pinnedHttp, request)
            val reason = try {
                session.finished.await()
            } finally {
                session.cleanup()
            }

            clearPendingQueue()
            synchronized(controlLock) {
                if (activeCredsKey != key) return
                activeSession = null
                _connectionState.value = ConnectionState.Offline
            }

            if (reason == DisconnectReason.UserStopped || reason == DisconnectReason.AuthorityLost) {
                return
            }

            attempts = if (session.opened) 0 else (attempts + 1).coerceAtMost(6)
            val baseDelay = (1_000L shl attempts).coerceAtMost(60_000L)
            val jitter = Random.nextLong(250L)
            coroutineScope {
                val waitJob = async { reconnectDelay(baseDelay + jitter) }
                try {
                    select {
                        waitJob.onAwait { }
                        networkChanges.onReceive { }
                    }
                } finally {
                    waitJob.cancel()
                }
            }
        }
    }

    private fun buildWsUrl(originUri: URI): String {
        val scheme = if (originUri.scheme.equals("http", ignoreCase = true)) "http" else "https"
        val host = if (':' in originUri.host && !originUri.host.startsWith("[")) "[${originUri.host}]" else originUri.host
        val portPart = if (originUri.port > 0) ":${originUri.port}" else ""
        return "$scheme://$host$portPart${JarvisProtocol.JARVIS_WS_PATH}"
    }

    private inner class Session(
        private val credentials: PairingCredentials,
        private val key: String,
    ) : WebSocketListener() {
        val finished = CompletableDeferred<DisconnectReason>()
        private val sessionScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        @Volatile var socket: WebSocket? = null
        @Volatile var opened = false
        @Volatile var closed = false
        @Volatile private var lastInboundAtMs = clock()
        @Volatile private var disconnectNotified = false

        private val e2eeLock = Any()
        private val ephemeralKeyPair: KeyPair? = if (enableE2ee) e2eeKeyPairFactory() else null
        private val clientSalt: ByteArray? = if (enableE2ee) E2eeCrypto.generateSalt(16) else null
        private var activeE2eeKey: ByteArray? = null
        private var priorE2eeKey: ByteArray? = null
        private var pendingHelloE2eeKey: ByteArray? = null

        fun start(http: OkHttpClient, request: Request) {
            val serverPub = credentials.serverPubKeySpkiB64
            if (enableE2ee && encryptHelloWhenServerKeyPresent && !serverPub.isNullOrBlank()) {
                val kp = ephemeralKeyPair
                if (kp != null) {
                    val epochSalt = (credentials.sessionEpoch.coerceAtLeast(1L)).toString().toByteArray(Charsets.UTF_8)
                    val derivedEpochKey = runCatching {
                        E2eeCrypto.deriveSessionKey(kp.private, serverPub, epochSalt)
                    }.getOrNull()
                    val derivedClientKey = clientSalt?.let { salt ->
                        runCatching {
                            E2eeCrypto.deriveSessionKey(kp.private, serverPub, salt)
                        }.getOrNull()
                    }
                    synchronized(e2eeLock) {
                        activeE2eeKey = derivedEpochKey
                        pendingHelloE2eeKey = derivedClientKey
                    }
                }
            }
            socket = http.newWebSocket(request, this)
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            val subproto = response.header("Sec-WebSocket-Protocol")
            if (subproto != JarvisProtocol.JARVIS_PROTOCOL) {
                webSocket.close(1002, "Invalid subprotocol")
                finishWith(DisconnectReason.AuthorityLost, "Missing or invalid Sec-WebSocket-Protocol: $subproto")
                return
            }
            synchronized(controlLock) {
                if (activeCredsKey != key || activeSession !== this) {
                    webSocket.cancel()
                    finishWith(DisconnectReason.UserStopped, "Superseded")
                    return
                }
                opened = true
                lastInboundAtMs = clock()
            }
            startWriterLoop(webSocket)
            startHeartbeatLoop(webSocket)
            sendHello()
        }

        fun sendHello(): Boolean {
            val activeCreds = synchronized(controlLock) {
                lastCredentials?.takeIf { activeCredsKey == key }
            } ?: credentials
            val revEnabled = (reverseMcpStateProviderOverride ?: reverseMcpStateProvider).invoke(activeCreds)
            val e2eeHello = if (enableE2ee && ephemeralKeyPair != null && clientSalt != null) {
                E2eeHelloDto(
                    enabled = true,
                    client_pub_spki_b64 = E2eeCrypto.encodeSpkiB64(ephemeralKeyPair.public),
                    hkdf_salt_b64 = Base64.getEncoder().encodeToString(clientSalt),
                )
            } else {
                E2eeHelloDto(enabled = false)
            }
            val helloPayload = ControlHelloPayload(
                device_id = activeCreds.deviceId,
                last_session_epoch = _sessionEpoch.value.takeIf { it > 0L },
                last_seq_id = _lastSeqId.value.takeIf { it > 0L },
                role = activeCreds.role.wire,
                capabilities = JarvisProtocol.capabilitiesFor(revEnabled),
                reverse_mcp = ReverseMcpCapabilityDto(
                    enabled = revEnabled,
                    package_name = packageName,
                    default_port = defaultMcpPort,
                ),
                e2ee = e2eeHello,
            )
            return enqueue(
                stream = JarvisProtocol.STREAM_CONTROL,
                type = "control.hello",
                payload = JarvisProtocol.encodePayload(helloPayload),
                priority = JarvisProtocol.PRIORITY_P0,
                encrypt = encryptHelloWhenServerKeyPresent && synchronized(e2eeLock) { activeE2eeKey != null },
            )
        }

        private fun startWriterLoop(ws: WebSocket) {
            sessionScope.launch {
                while (isActive && !closed) {
                    val item = synchronized(queueLock) { nextQueuedItemLocked() }
                    if (item == null) {
                        writeSignal.receiveCatching()
                        continue
                    }
                    if (item.priority == JarvisProtocol.PRIORITY_P3 &&
                        item.coalesceKey != null &&
                        ws.queueSize() > SEND_HIGH_WATER_MARK
                    ) {
                        // Drop only coalescible P3 frames (e.g. viewport.ack) under backpressure;
                        // never drop non-coalesced Stream A audio frames.
                        continue
                    }
                    if ((item.priority in JarvisProtocol.PRIORITY_P1..JarvisProtocol.PRIORITY_P2 ||
                            (item.priority == JarvisProtocol.PRIORITY_P3 && item.coalesceKey == null)) &&
                        ws.queueSize() > SEND_HIGH_WATER_MARK
                    ) {
                        delay(10L)
                    }
                    val plainJson = JarvisProtocol.encode(item.envelope)
                    val wireText = if (item.encrypt) {
                        val keyBytes = synchronized(e2eeLock) { activeE2eeKey }
                        if (keyBytes != null) {
                            JarvisProtocol.encode(E2eeCrypto.encryptEnvelope(plainJson, keyBytes))
                        } else {
                            plainJson
                        }
                    } else {
                        plainJson
                    }
                    if (!ws.send(wireText)) {
                        finishWith(DisconnectReason.TransportError, "WebSocket send failed")
                        return@launch
                    }
                }
            }
        }

        private fun startHeartbeatLoop(ws: WebSocket) {
            val pollMs = minOf(heartbeatIntervalMs / 2L, 1_000L).coerceAtLeast(25L)
            sessionScope.launch {
                var lastPingSentAt = clock()
                while (isActive && !closed) {
                    delay(pollMs)
                    if (closed) return@launch
                    val now = clock()
                    if (now - lastInboundAtMs > heartbeatTimeoutMs) {
                        clearPendingQueue()
                        finishWith(DisconnectReason.HeartbeatTimeout, "No server frame within ${heartbeatTimeoutMs}ms")
                        ws.close(4000, "heartbeat_timeout")
                        return@launch
                    }
                    if (now - lastPingSentAt >= heartbeatIntervalMs) {
                        lastPingSentAt = now
                        enqueue(
                            stream = JarvisProtocol.STREAM_CONTROL,
                            type = "control.ping",
                            payload = JarvisProtocol.encodePayload(ControlPingPongPayload(ts = now)),
                            priority = JarvisProtocol.PRIORITY_P0,
                            coalesceKey = "control.ping",
                        )
                    }
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val (envelope, e2eeRejected) = decodeInbound(text)
            if (e2eeRejected) {
                webSocket.close(4002, "E2EE_REQUIRED")
                finishWith(DisconnectReason.TransportError, "E2EE_REQUIRED: plaintext frame rejected while E2EE active")
                return
            }
            if (envelope == null) return
            lastInboundAtMs = clock()
            envelope.session_epoch?.let { epoch ->
                if (epoch > 0L && epoch != _sessionEpoch.value) {
                    _sessionEpoch.value = epoch
                    _lastSeqId.value = 0L
                }
            }
            envelope.seq_id?.let { seq ->
                if (seq > _lastSeqId.value) {
                    _lastSeqId.value = seq
                }
            }

            when (envelope.type) {
                "control.ping" -> {
                    val pingTs = (envelope.payload["ts"] as? JsonPrimitive)?.content?.toLongOrNull()
                    enqueue(
                        stream = JarvisProtocol.STREAM_CONTROL,
                        type = "control.pong",
                        payload = JarvisProtocol.encodePayload(
                            ControlPingPongPayload(ts = clock(), echo_ts = pingTs),
                        ),
                        priority = JarvisProtocol.PRIORITY_P0,
                        coalesceKey = "control.pong",
                    )
                }
                "control.pong" -> Unit
                "control.hello_ack" -> {
                    val ack = runCatching {
                        JarvisProtocol.decodePayload<HelloAckPayload>(envelope.payload)
                    }.getOrNull() ?: return
                    handleHelloAck(ack)
                }
                "control.snapshot_resync" -> {
                    val snap = runCatching {
                        JarvisProtocol.decodePayload<SnapshotResyncPayload>(envelope.payload)
                    }.getOrNull() ?: return
                    if (snap.session_epoch > 0L) _sessionEpoch.value = snap.session_epoch
                    if (snap.seq_id >= 0L) _lastSeqId.value = snap.seq_id
                    _connectionState.value = ConnectionState.Online
                    listeners.forEach { it.onSnapshotResync(snap) }
                }
                else -> {
                    listeners.forEach { it.onEnvelope(envelope) }
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            // Jarvis protocol forbids binary frames; ignore/log cleanly.
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
            finishWith(mapCloseReason(code), "WS closing $code: $reason")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            finishWith(mapCloseReason(code), "WS closed $code: $reason")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val reason = when (response?.code) {
                401, 403 -> DisconnectReason.AuthorityLost
                else -> DisconnectReason.TransportError
            }
            response?.close()
            finishWith(reason, t.message ?: "WebSocket failure")
        }

        private fun handleHelloAck(ack: HelloAckPayload) {
            if (ack.session_epoch > 0L) {
                if (ack.session_epoch != _sessionEpoch.value) {
                    _lastSeqId.value = 0L
                }
                _sessionEpoch.value = ack.session_epoch
            }
            val e2ee = ack.e2ee
            val kp = ephemeralKeyPair
            if (enableE2ee && e2ee?.enabled == true && kp != null) {
                val serverPub = e2ee.server_pub_spki_b64 ?: ack.server_pub_spki_b64
                val saltBytes = e2ee.hkdf_salt_b64?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
                    ?: clientSalt
                if (!serverPub.isNullOrBlank() && saltBytes != null) {
                    runCatching {
                        E2eeCrypto.deriveSessionKey(kp.private, serverPub, saltBytes)
                    }.getOrNull()?.let { newKey ->
                        synchronized(e2eeLock) {
                            priorE2eeKey?.fill(0)
                            priorE2eeKey = activeE2eeKey
                            activeE2eeKey = newKey
                            pendingHelloE2eeKey?.fill(0)
                            pendingHelloE2eeKey = null
                        }
                    }
                }
            }
            _connectionState.value = ConnectionState.Online
            listeners.forEach { it.onHelloAck(ack) }
        }

        private fun decodeInbound(raw: String): Pair<JarvisEnvelope?, Boolean> {
            val obj = runCatching {
                JarvisProtocol.json.parseToJsonElement(raw) as? JsonObject
            }.getOrNull() ?: return null to false

            val isE2ee = (obj["v"] as? JsonPrimitive)?.content == "1" &&
                (obj["alg"] as? JsonPrimitive)?.content == JarvisProtocol.E2EE_ALG &&
                obj.containsKey("iv") && obj.containsKey("ct") && obj.containsKey("tag")

            val jsonText = if (isE2ee) {
                val env = runCatching { JarvisProtocol.decodePayload<E2eeEnvelope>(obj) }.getOrNull()
                    ?: return null to false
                decryptWithActiveOrPrior(env) ?: return null to false
            } else {
                val e2eeActive = synchronized(e2eeLock) { activeE2eeKey != null }
                if (e2eeActive) {
                    return null to true
                }
                raw
            }
            val decoded = runCatching { JarvisProtocol.decode<JarvisEnvelope>(jsonText) }.getOrNull()
            return decoded to false
        }

        private fun decryptWithActiveOrPrior(envelope: E2eeEnvelope): String? {
            val (current, prior, pendingHello) = synchronized(e2eeLock) {
                Triple(activeE2eeKey, priorE2eeKey, pendingHelloE2eeKey)
            }
            if (current != null) {
                val decrypted = runCatching { E2eeCrypto.decryptEnvelope(envelope, current) }.getOrNull()
                if (decrypted != null) return decrypted
            }
            if (prior != null) {
                val decrypted = runCatching { E2eeCrypto.decryptEnvelope(envelope, prior) }.getOrNull()
                if (decrypted != null) return decrypted
            }
            if (pendingHello != null) {
                val decrypted = runCatching { E2eeCrypto.decryptEnvelope(envelope, pendingHello) }.getOrNull()
                if (decrypted != null) return decrypted
            }
            return null
        }

        private fun mapCloseReason(code: Int): DisconnectReason = when (code) {
            4000 -> DisconnectReason.HeartbeatTimeout
            4001 -> DisconnectReason.AuthorityLost
            1001 -> DisconnectReason.ServiceClosed
            1000 -> DisconnectReason.UserStopped
            else -> DisconnectReason.TransportError
        }

        private fun finishWith(reason: DisconnectReason, detail: String?) {
            closed = true
            clearPendingQueue()
            if (!disconnectNotified && reason != DisconnectReason.UserStopped) {
                disconnectNotified = true
                listeners.forEach { it.onDisconnected(reason, detail) }
            }
            finished.complete(reason)
        }

        fun dispose(reason: DisconnectReason, detail: String?) {
            closed = true
            socket?.cancel()
            finishWith(reason, detail)
        }

        fun cleanup() {
            closed = true
            sessionScope.coroutineContext[Job]?.cancel()
            synchronized(e2eeLock) {
                activeE2eeKey?.fill(0)
                activeE2eeKey = null
                priorE2eeKey?.fill(0)
                priorE2eeKey = null
                pendingHelloE2eeKey?.fill(0)
                pendingHelloE2eeKey = null
            }
        }
    }

    companion object {
        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 5_000L
        const val DEFAULT_HEARTBEAT_TIMEOUT_MS = 8_000L
        private const val SEND_HIGH_WATER_MARK = 262_144L
        private const val MAX_P3_QUEUE = 8

        fun defaultPriorityForStream(stream: String): Int = when (stream) {
            JarvisProtocol.STREAM_CONTROL -> JarvisProtocol.PRIORITY_P0
            JarvisProtocol.STREAM_A2UI -> JarvisProtocol.PRIORITY_P1
            JarvisProtocol.STREAM_AGUI, JarvisProtocol.STREAM_REVERSE_MCP -> JarvisProtocol.PRIORITY_P2
            else -> JarvisProtocol.PRIORITY_P3
        }

        fun defaultWsHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .build()
    }
}
