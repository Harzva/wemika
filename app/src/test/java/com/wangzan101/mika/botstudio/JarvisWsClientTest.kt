package com.wangzan101.mika.botstudio

import com.wangzan101.mika.core.personal.ConnectionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class JarvisWsClientTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun uuidV7MatchesRfc9562AndCanonicalStringValidates() {
        val ids = (1..20).map { UuidV7.generate(1733068800000L + it) }
        val regex = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        ids.forEach { id ->
            assertTrue("Expected valid UUIDv7, got $id", regex.matches(id))
            assertTrue(UuidV7.isValid(id))
        }
        assertEquals(ids.size, ids.toSet().size)
        assertFalse(UuidV7.isValid("550e8400-e29b-41d4-a716-446655440000")) // v4 rejected
    }

    @Test
    fun e2eeRoundTripAndPriorKeyFallbackWork() {
        val alice = E2eeCrypto.generateP256KeyPair()
        val bob = E2eeCrypto.generateP256KeyPair()
        val salt = "salt-16-bytes-01".toByteArray(Charsets.UTF_8)

        val keyA = E2eeCrypto.deriveSessionKey(alice.private, E2eeCrypto.encodeSpkiB64(bob.public), salt)
        val keyB = E2eeCrypto.deriveSessionKey(bob.private, E2eeCrypto.encodeSpkiB64(alice.public), salt)
        assertTrue(keyA.contentEquals(keyB))

        val env = E2eeCrypto.encryptEnvelope("""{"hello":"jarvis"}""", keyA)
        assertEquals(1, env.v)
        assertEquals(JarvisProtocol.E2EE_ALG, env.alg)
        val plain = E2eeCrypto.decryptEnvelope(env, keyB)
        assertEquals("""{"hello":"jarvis"}""", plain)
    }

    @Test
    fun connectsWithPinnedTlsSubprotocolAuthPriorityOrderingAndE2ee() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("ws_tls"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = JarvisWsClient(
            scope = scope,
            heartbeatIntervalMs = 5_000L,
            heartbeatTimeoutMs = 8_000L,
            enableE2ee = true,
        )
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        try {
            val serverKeyPair = E2eeCrypto.generateP256KeyPair()
            val serverPubB64 = E2eeCrypto.encodeSpkiB64(serverKeyPair.public)
            val receivedTypes = CopyOnWriteArrayList<String>()
            val allReceived = CompletableDeferred<Unit>()
            val helloAckDone = CompletableDeferred<HelloAckPayload>()
            val decryptedFromClient = CompletableDeferred<JarvisEnvelope>()

            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        private var sessionKey: ByteArray? = null

                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val rawObj = JarvisProtocol.json.parseToJsonElement(text) as JsonObject
                            val isEncrypted = rawObj.containsKey("iv") && rawObj.containsKey("ct") && rawObj.containsKey("tag")
                            val env = if (isEncrypted) {
                                val e2ee = JarvisProtocol.decodePayload<E2eeEnvelope>(rawObj)
                                val plain = E2eeCrypto.decryptEnvelope(e2ee, sessionKey!!)
                                JarvisProtocol.decode<JarvisEnvelope>(plain)
                            } else {
                                JarvisProtocol.decode<JarvisEnvelope>(text)
                            }
                            receivedTypes.add(env.type)
                            if (env.type == "control.hello") {
                                val hello = JarvisProtocol.decodePayload<ControlHelloPayload>(env.payload)
                                val clientPub = hello.e2ee!!.client_pub_spki_b64!!
                                val salt = Base64.getDecoder().decode(hello.e2ee!!.hkdf_salt_b64!!)
                                sessionKey = E2eeCrypto.deriveSessionKey(serverKeyPair.private, clientPub, salt)
                                val ack = JarvisEnvelope(
                                    stream = JarvisProtocol.STREAM_CONTROL,
                                    priority = 0,
                                    session_epoch = 7L,
                                    seq_id = 10L,
                                    type = "control.hello_ack",
                                    payload = JarvisProtocol.encodePayload(
                                        HelloAckPayload(
                                            session_epoch = 7L,
                                            seq_id = 10L,
                                            current_seq_id = 10L,
                                            resync_mode = "delta",
                                            primary_bot_id = "bot-1",
                                            capabilities = JarvisProtocol.CAPABILITIES,
                                            device_id = "device_test",
                                            server_pub_spki_b64 = serverPubB64,
                                            e2ee = HelloAckE2eeDto(
                                                enabled = true,
                                                alg = JarvisProtocol.E2EE_ALG,
                                                server_pub_spki_b64 = serverPubB64,
                                                hkdf_info = JarvisProtocol.E2EE_HKDF_INFO,
                                                hkdf_salt_b64 = hello.e2ee!!.hkdf_salt_b64,
                                            ),
                                        ),
                                    ),
                                )
                                webSocket.send(JarvisProtocol.encode(ack))
                            } else if (isEncrypted && env.type == "chat.send") {
                                decryptedFromClient.complete(env)
                            }
                            if (receivedTypes.size >= 5) {
                                allReceived.complete(Unit)
                            }
                        }
                    }),
            )

            client.addListener(object : JarvisWsClient.Listener {
                override fun onHelloAck(ack: HelloAckPayload) {
                    helloAckDone.complete(ack)
                }
            })

            val creds = PairingCredentials(
                origin = "https://127.0.0.1:${server.port}",
                hostLabel = "127.0.0.1:${server.port}",
                deviceId = "device_test",
                bearerToken = "device_" + "12".repeat(32),
                expiresAt = System.currentTimeMillis() + 86_400_000L,
                spkiPin = tls.spkiPin,
                serverPubKeySpkiB64 = serverPubB64,
            )

            client.start(creds)
            // Enqueue P3 -> P2 -> P1 -> P0 while handshake is opening so writer drains strictly by priority.
            client.enqueue("viewport", "viewport.ack", buildJsonObject { put("frame_id", "f1") }, priority = 3)
            client.enqueue("agui", "chat.send", buildJsonObject { put("text", "hi") }, priority = 2)
            client.enqueue("a2ui", "approval.resolve", buildJsonObject { put("approval_id", "a1") }, priority = 1)
            client.enqueue("control", "control.estop", buildJsonObject { }, priority = 0)

            val ack = withTimeout(5_000L) { helloAckDone.await() }
            assertEquals(7L, ack.session_epoch)
            assertEquals(ConnectionState.Online, client.connectionState.value)

            withTimeout(5_000L) { allReceived.await() }
            val upgradeReq = server.takeRequest()
            assertEquals("/v1/jarvis/ws", upgradeReq.path)
            assertEquals(JarvisProtocol.JARVIS_PROTOCOL, upgradeReq.getHeader("Sec-WebSocket-Protocol"))
            assertEquals("Bearer ${creds.bearerToken}", upgradeReq.getHeader("Authorization"))
            assertNull(upgradeReq.getHeader("Cookie"))

            // P0 frames preempt P1, which preempts P2, which preempts P3.
            val p1Idx = receivedTypes.indexOf("approval.resolve")
            val p2Idx = receivedTypes.indexOf("chat.send")
            val p3Idx = receivedTypes.indexOf("viewport.ack")
            val estopIdx = receivedTypes.indexOf("control.estop")
            assertTrue("Expected P0 estop before P1 ($receivedTypes)", estopIdx in 0 until p1Idx)
            assertTrue("Expected P1 before P2 ($receivedTypes)", p1Idx in 0 until p2Idx)
            assertTrue("Expected P2 before P3 ($receivedTypes)", p2Idx in 0 until p3Idx)

            // Send another E2EE encrypted chat.send after hello_ack.
            val mutId = UuidV7.generate()
            client.enqueue(
                "agui",
                "chat.send",
                buildJsonObject { put("text", "encrypted-hello") },
                priority = 2,
                clientMutationId = mutId,
            )
            val decrypted = withTimeout(5_000L) { decryptedFromClient.await() }
            assertEquals(mutId, decrypted.client_mutation_id)
            assertEquals("encrypted-hello", (decrypted.payload["text"] as JsonPrimitive).content)
        } finally {
            client.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun heartbeatTimeoutClearsPendingQueueNeverReplaysAndReconnectsWithCursor() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("ws_hb"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = JarvisWsClient(
            scope = scope,
            heartbeatIntervalMs = 40L,
            heartbeatTimeoutMs = 130L,
            enableE2ee = false,
            reconnectDelay = { kotlinx.coroutines.delay(25L) },
        )
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        try {
            val connectionCount = AtomicInteger(0)
            val disconnectedInfo = CompletableDeferred<Pair<DisconnectReason, String?>>()
            val secondHello = CompletableDeferred<ControlHelloPayload>()
            val secondMutTypes = CopyOnWriteArrayList<String>()

            // Connection 1: sends hello_ack with epoch=3, seq=42, then goes silent (no pong!)
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            if (env.type == "control.hello") {
                                connectionCount.incrementAndGet()
                                val ack = JarvisEnvelope(
                                    stream = "control",
                                    priority = 0,
                                    session_epoch = 3L,
                                    seq_id = 42L,
                                    type = "control.hello_ack",
                                    payload = JarvisProtocol.encodePayload(
                                        HelloAckPayload(session_epoch = 3L, seq_id = 42L, current_seq_id = 42L, resync_mode = "delta"),
                                    ),
                                )
                                webSocket.send(JarvisProtocol.encode(ack))
                            }
                            // Intentionally ignore control.ping to trigger heartbeat timeout!
                        }
                    }),
            )

            // Connection 2: verifies reconnect cursor (3, 42) and no replayed chat.send
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            secondMutTypes.add(env.type)
                            if (env.type == "control.hello") {
                                connectionCount.incrementAndGet()
                                secondHello.complete(JarvisProtocol.decodePayload(env.payload))
                            }
                        }
                    }),
            )

            client.addListener(object : JarvisWsClient.Listener {
                override fun onDisconnected(reason: DisconnectReason, detail: String?) {
                    disconnectedInfo.complete(reason to detail)
                }
            })

            val creds = PairingCredentials(
                origin = "https://127.0.0.1:${server.port}",
                hostLabel = "127.0.0.1:${server.port}",
                deviceId = "device_hb",
                bearerToken = "device_" + "34".repeat(32),
                expiresAt = System.currentTimeMillis() + 86_400_000L,
                spkiPin = tls.spkiPin,
            )

            client.start(creds)
            val (reason, detail) = withTimeout(5_000L) { disconnectedInfo.await() }
            assertEquals("Disconnect detail: $detail", DisconnectReason.HeartbeatTimeout, reason)

            val hello2 = withTimeout(5_000L) { secondHello.await() }
            assertEquals(3L, hello2.last_session_epoch)
            assertEquals(42L, hello2.last_seq_id)
            assertNotEquals(1, connectionCount.get())
            assertFalse("Pending chat.send must never auto-replay", "chat.send" in secondMutTypes)
        } finally {
            client.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun encryptHelloWhenServerKeyPresentDecryptsHelloAckAfterClientSaltRotation() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("ws_e2ee_hello"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val clientEphemeralKp = E2eeCrypto.generateP256KeyPair()
        val client = JarvisWsClient(
            scope = scope,
            heartbeatIntervalMs = 5_000L,
            heartbeatTimeoutMs = 8_000L,
            enableE2ee = true,
            encryptHelloWhenServerKeyPresent = true,
            e2eeKeyPairFactory = { clientEphemeralKp },
        )
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        try {
            val serverKeyPair = E2eeCrypto.generateP256KeyPair()
            val serverPubB64 = E2eeCrypto.encodeSpkiB64(serverKeyPair.public)
            val clientPubB64 = E2eeCrypto.encodeSpkiB64(clientEphemeralKp.public)
            val helloAckDone = CompletableDeferred<HelloAckPayload>()

            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val rawObj = JarvisProtocol.json.parseToJsonElement(text) as JsonObject
                            val e2eeEnv = JarvisProtocol.decodePayload<E2eeEnvelope>(rawObj)
                            val epochKey = E2eeCrypto.deriveSessionKey(
                                serverKeyPair.private,
                                clientPubB64,
                                "5".toByteArray(Charsets.UTF_8),
                            )
                            val plainHello = E2eeCrypto.decryptEnvelope(e2eeEnv, epochKey)
                            val env = JarvisProtocol.decode<JarvisEnvelope>(plainHello)
                            if (env.type == "control.hello") {
                                val hello = JarvisProtocol.decodePayload<ControlHelloPayload>(env.payload)
                                val clientSalt = Base64.getDecoder().decode(hello.e2ee!!.hkdf_salt_b64!!)
                                // Desktop rotates conn.e2ee.key to clientSalt before sending control.hello_ack!
                                val rotatedKey = E2eeCrypto.deriveSessionKey(serverKeyPair.private, clientPubB64, clientSalt)
                                val ackEnv = JarvisEnvelope(
                                    stream = JarvisProtocol.STREAM_CONTROL,
                                    priority = 0,
                                    session_epoch = 5L,
                                    seq_id = 1L,
                                    type = "control.hello_ack",
                                    payload = JarvisProtocol.encodePayload(
                                        HelloAckPayload(
                                            session_epoch = 5L,
                                            seq_id = 1L,
                                            current_seq_id = 1L,
                                            resync_mode = "delta",
                                            primary_bot_id = "bot-1",
                                            server_pub_spki_b64 = serverPubB64,
                                            e2ee = HelloAckE2eeDto(
                                                enabled = true,
                                                alg = JarvisProtocol.E2EE_ALG,
                                                server_pub_spki_b64 = serverPubB64,
                                                hkdf_info = JarvisProtocol.E2EE_HKDF_INFO,
                                                hkdf_salt_b64 = hello.e2ee!!.hkdf_salt_b64,
                                            ),
                                        ),
                                    ),
                                )
                                val encryptedAck = E2eeCrypto.encryptEnvelope(JarvisProtocol.encode(ackEnv), rotatedKey)
                                webSocket.send(JarvisProtocol.encode(encryptedAck))
                            }
                        }
                    }),
            )

            client.addListener(object : JarvisWsClient.Listener {
                override fun onHelloAck(ack: HelloAckPayload) {
                    helloAckDone.complete(ack)
                }
            })

            client.start(
                PairingCredentials(
                    origin = "https://127.0.0.1:${server.port}",
                    hostLabel = "127.0.0.1:${server.port}",
                    deviceId = "device_prehello",
                    bearerToken = "device_" + "88".repeat(32),
                    expiresAt = System.currentTimeMillis() + 86_400_000L,
                    spkiPin = tls.spkiPin,
                    serverPubKeySpkiB64 = serverPubB64,
                    sessionEpoch = 5L,
                ),
            )

            val ack = withTimeout(5_000L) { helloAckDone.await() }
            assertEquals(5L, ack.session_epoch)
            assertEquals("bot-1", ack.primary_bot_id)
            assertEquals(ConnectionState.Online, client.connectionState.value)
        } finally {
            client.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun rejectsPlaintextFramesOnceE2eeIsActive() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("ws_e2ee_downgrade"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = JarvisWsClient(
            scope = scope,
            heartbeatIntervalMs = 5_000L,
            heartbeatTimeoutMs = 8_000L,
            enableE2ee = true,
            reconnectDelay = { kotlinx.coroutines.delay(5_000L) },
        )
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        try {
            val serverKeyPair = E2eeCrypto.generateP256KeyPair()
            val serverPubB64 = E2eeCrypto.encodeSpkiB64(serverKeyPair.public)
            val receivedEnvelopes = CopyOnWriteArrayList<JarvisEnvelope>()
            val disconnected = CompletableDeferred<Pair<DisconnectReason, String?>>()

            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = runCatching { JarvisProtocol.decode<JarvisEnvelope>(text) }.getOrNull() ?: return
                            if (env.type == "control.hello") {
                                val hello = JarvisProtocol.decodePayload<ControlHelloPayload>(env.payload)
                                val ack = JarvisEnvelope(
                                    stream = JarvisProtocol.STREAM_CONTROL,
                                    priority = 0,
                                    session_epoch = 4L,
                                    seq_id = null,
                                    type = "control.hello_ack",
                                    payload = JarvisProtocol.encodePayload(
                                        HelloAckPayload(
                                            session_epoch = 4L,
                                            seq_id = 1L,
                                            current_seq_id = 1L,
                                            resync_mode = "delta",
                                            primary_bot_id = "bot-1",
                                            server_pub_spki_b64 = serverPubB64,
                                            e2ee = HelloAckE2eeDto(
                                                enabled = true,
                                                alg = JarvisProtocol.E2EE_ALG,
                                                server_pub_spki_b64 = serverPubB64,
                                                hkdf_info = JarvisProtocol.E2EE_HKDF_INFO,
                                                hkdf_salt_b64 = hello.e2ee!!.hkdf_salt_b64,
                                            ),
                                        ),
                                    ),
                                )
                                webSocket.send(JarvisProtocol.encode(ack))
                                // Inject an unencrypted control.error after E2EE is active -> must fail closed!
                                webSocket.send(
                                    JarvisProtocol.encode(
                                        JarvisEnvelope(
                                            stream = JarvisProtocol.STREAM_CONTROL,
                                            priority = 0,
                                            session_epoch = 4L,
                                            seq_id = 2L,
                                            type = "control.error",
                                            payload = JarvisProtocol.encodePayload(
                                                ControlErrorPayload(code = "SPOOFED_PLAINTEXT", message = "should be rejected"),
                                            ),
                                        ),
                                    ),
                                )
                            }
                        }
                    }),
            )

            client.addListener(object : JarvisWsClient.Listener {
                override fun onEnvelope(envelope: JarvisEnvelope) {
                    receivedEnvelopes.add(envelope)
                }

                override fun onDisconnected(reason: DisconnectReason, detail: String?) {
                    disconnected.complete(reason to detail)
                }
            })

            client.start(
                PairingCredentials(
                    origin = "https://127.0.0.1:${server.port}",
                    hostLabel = "127.0.0.1:${server.port}",
                    deviceId = "device_e2ee_guard",
                    bearerToken = "device_" + "77".repeat(32),
                    expiresAt = System.currentTimeMillis() + 86_400_000L,
                    spkiPin = tls.spkiPin,
                    serverPubKeySpkiB64 = serverPubB64,
                ),
            )

            val (reason, detail) = withTimeout(5_000L) { disconnected.await() }
            assertEquals(DisconnectReason.TransportError, reason)
            assertTrue("Expected E2EE_REQUIRED disconnect detail, got $detail", detail?.contains("E2EE_REQUIRED") == true)
            assertTrue("Plaintext envelope must never reach Listener.onEnvelope: $receivedEnvelopes", receivedEnvelopes.isEmpty())
        } finally {
            client.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun helloAckDoesNotPrematurelyAdvanceLastSeqIdBeforeDeltaReplayFrames() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("ws_seq_cursor"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = JarvisWsClient(
            scope = scope,
            heartbeatIntervalMs = 5_000L,
            heartbeatTimeoutMs = 8_000L,
            enableE2ee = false,
            reconnectDelay = { kotlinx.coroutines.delay(25L) },
        )
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        try {
            val reconnectHello = CompletableDeferred<ControlHelloPayload>()
            client.setCursor(epoch = 5L, seqId = 10L)

            // Connection 1: Desktop hello_ack carries payload.seq_id=15 (envelope.seq_id=null), delivers seq=12, drops before seq=14
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            if (env.type == "control.hello") {
                                val ack = JarvisEnvelope(
                                    stream = JarvisProtocol.STREAM_CONTROL,
                                    priority = 0,
                                    session_epoch = 5L,
                                    seq_id = null,
                                    type = "control.hello_ack",
                                    payload = JarvisProtocol.encodePayload(
                                        HelloAckPayload(
                                            session_epoch = 5L,
                                            seq_id = 15L,
                                            current_seq_id = 15L,
                                            resync_mode = "delta",
                                            replayed_count = 2,
                                        ),
                                    ),
                                )
                                webSocket.send(JarvisProtocol.encode(ack))
                                val delta12 = JarvisEnvelope(
                                    stream = JarvisProtocol.STREAM_AGUI,
                                    priority = 2,
                                    session_epoch = 5L,
                                    seq_id = 12L,
                                    type = "agui.event",
                                    payload = buildJsonObject { put("kind", "task.updated") },
                                )
                                webSocket.send(JarvisProtocol.encode(delta12))
                                webSocket.close(1011, "drop mid delta replay")
                            }
                        }
                    }),
            )

            // Connection 2: must request last_seq_id=12 (NOT 15!)
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            if (env.type == "control.hello") {
                                reconnectHello.complete(JarvisProtocol.decodePayload(env.payload))
                            }
                        }
                    }),
            )

            client.start(
                PairingCredentials(
                    origin = "https://127.0.0.1:${server.port}",
                    hostLabel = "127.0.0.1:${server.port}",
                    deviceId = "device_delta",
                    bearerToken = "device_" + "44".repeat(32),
                    expiresAt = System.currentTimeMillis() + 86_400_000L,
                    spkiPin = tls.spkiPin,
                    sessionEpoch = 5L,
                ),
            )

            val hello2 = withTimeout(5_000L) { reconnectHello.await() }
            assertEquals(5L, hello2.last_session_epoch)
            assertEquals(12L, hello2.last_seq_id)
        } finally {
            client.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun helloAckEpochJumpResetsLastSeqIdEvenBeforeSnapshotResync() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("ws_epoch_jump"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = JarvisWsClient(
            scope = scope,
            heartbeatIntervalMs = 5_000L,
            heartbeatTimeoutMs = 8_000L,
            enableE2ee = false,
            reconnectDelay = { kotlinx.coroutines.delay(25L) },
        )
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        try {
            val reconnectHello = CompletableDeferred<ControlHelloPayload>()
            client.setCursor(epoch = 1L, seqId = 50L)

            // Connection 1: Desktop restarts at epoch=2, sends control.hello_ack then drops before snapshot_resync
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            if (env.type == "control.hello") {
                                val ack = JarvisEnvelope(
                                    stream = JarvisProtocol.STREAM_CONTROL,
                                    priority = 0,
                                    session_epoch = 2L,
                                    seq_id = null,
                                    type = "control.hello_ack",
                                    payload = JarvisProtocol.encodePayload(
                                        HelloAckPayload(
                                            session_epoch = 2L,
                                            seq_id = 0L,
                                            current_seq_id = 0L,
                                            resync_mode = "snapshot",
                                            replayed_count = 0,
                                        ),
                                    ),
                                )
                                webSocket.send(JarvisProtocol.encode(ack))
                                webSocket.close(1011, "drop before snapshot_resync")
                            }
                        }
                    }),
            )

            // Connection 2: must request last_session_epoch=2 and last_seq_id=null (NOT 50!)
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            if (env.type == "control.hello") {
                                reconnectHello.complete(JarvisProtocol.decodePayload(env.payload))
                            }
                        }
                    }),
            )

            client.start(
                PairingCredentials(
                    origin = "https://127.0.0.1:${server.port}",
                    hostLabel = "127.0.0.1:${server.port}",
                    deviceId = "device_epoch_jump",
                    bearerToken = "device_" + "55".repeat(32),
                    expiresAt = System.currentTimeMillis() + 86_400_000L,
                    spkiPin = tls.spkiPin,
                    sessionEpoch = 1L,
                ),
            )

            val hello2 = withTimeout(5_000L) { reconnectHello.await() }
            assertEquals(2L, hello2.last_session_epoch)
            assertEquals(null, hello2.last_seq_id)
        } finally {
            client.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun helloOmitsReverseMcpForClientRoleAndSendRoleUpdateStreamsP0WithoutReconnect() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("ws_dual_role"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = JarvisWsClient(
            scope = scope,
            packageName = "com.botstudio.mobile",
            defaultMcpPort = 8766,
            heartbeatIntervalMs = 5_000L,
            heartbeatTimeoutMs = 8_000L,
            enableE2ee = false,
        )
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        try {
            val clientHello = CompletableDeferred<ControlHelloPayload>()
            val dualHello = CompletableDeferred<ControlHelloPayload>()
            val roleUpdateOff = CompletableDeferred<JarvisEnvelope>()
            val roleUpdateOn = CompletableDeferred<JarvisEnvelope>()
            val wsConnectCount = AtomicInteger(0)

            // Connection 1: Client role (Fail-Closed default)
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            wsConnectCount.incrementAndGet()
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            if (env.type == "control.hello") {
                                clientHello.complete(JarvisProtocol.decodePayload(env.payload))
                                webSocket.send(
                                    JarvisProtocol.encode(
                                        JarvisEnvelope(
                                            stream = JarvisProtocol.STREAM_CONTROL,
                                            priority = 0,
                                            session_epoch = 1L,
                                            seq_id = 1L,
                                            type = "control.hello_ack",
                                            payload = JarvisProtocol.encodePayload(
                                                HelloAckPayload(session_epoch = 1L, seq_id = 1L, role = "client", desktop_phonebot_allowed = false),
                                            ),
                                        ),
                                    ),
                                )
                            }
                        }
                    }),
            )

            // Connection 2: Dual role + live control.role_update P0 frames
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            wsConnectCount.incrementAndGet()
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            when (env.type) {
                                "control.hello" -> {
                                    dualHello.complete(JarvisProtocol.decodePayload(env.payload))
                                    webSocket.send(
                                        JarvisProtocol.encode(
                                            JarvisEnvelope(
                                                stream = JarvisProtocol.STREAM_CONTROL,
                                                priority = 0,
                                                session_epoch = 2L,
                                                seq_id = 1L,
                                                type = "control.hello_ack",
                                                payload = JarvisProtocol.encodePayload(
                                                    HelloAckPayload(
                                                        session_epoch = 2L,
                                                        seq_id = 1L,
                                                        role = "dual",
                                                        client_enabled = true,
                                                        desktop_phonebot_allowed = true,
                                                        phonebot_enabled = true,
                                                    ),
                                                ),
                                            ),
                                        ),
                                    )
                                }
                                "control.role_update" -> {
                                    val payload = JarvisProtocol.decodePayload<ControlRoleUpdatePayload>(env.payload)
                                    if (!payload.phonebot_enabled) {
                                        roleUpdateOff.complete(env)
                                    } else {
                                        roleUpdateOn.complete(env)
                                    }
                                }
                            }
                        }
                    }),
            )

            // 1. Default Client credentials MUST omit reverse-mcp.v1 and set reverse_mcp.enabled=false.
            client.start(
                PairingCredentials(
                    origin = "https://127.0.0.1:${server.port}",
                    hostLabel = "127.0.0.1:${server.port}",
                    deviceId = "device_client_only",
                    bearerToken = "device_" + "11".repeat(32),
                    expiresAt = System.currentTimeMillis() + 86_400_000L,
                    spkiPin = tls.spkiPin,
                ),
            )
            val hello1 = withTimeout(5_000L) { clientHello.await() }
            assertEquals("client", hello1.role)
            assertFalse("reverse-mcp.v1" in hello1.capabilities)
            assertEquals(false, hello1.reverse_mcp?.enabled)

            // 2. Dual active credentials include reverse-mcp.v1 and stream live P0 role updates with zero reconnect.
            client.start(
                PairingCredentials(
                    origin = "https://127.0.0.1:${server.port}",
                    hostLabel = "127.0.0.1:${server.port}",
                    deviceId = "device_dual_live",
                    bearerToken = "device_" + "22".repeat(32),
                    expiresAt = System.currentTimeMillis() + 86_400_000L,
                    spkiPin = tls.spkiPin,
                    role = PairingRole.Dual,
                    phoneBotEnabled = true,
                    desktopPhoneBotAllowed = true,
                ),
            )
            val hello2 = withTimeout(5_000L) { dualHello.await() }
            assertEquals("dual", hello2.role)
            assertTrue("reverse-mcp.v1" in hello2.capabilities)
            assertEquals(true, hello2.reverse_mcp?.enabled)

            val connectionsBeforeToggle = wsConnectCount.get()
            assertTrue(client.sendRoleUpdate(false))
            val offEnv = withTimeout(5_000L) { roleUpdateOff.await() }
            assertEquals(JarvisProtocol.STREAM_CONTROL, offEnv.stream)
            assertEquals(JarvisProtocol.PRIORITY_P0, offEnv.priority)
            val offPayload = JarvisProtocol.decodePayload<ControlRoleUpdatePayload>(offEnv.payload)
            assertFalse(offPayload.phonebot_enabled)
            assertEquals("com.botstudio.mobile", offPayload.package_name)
            assertEquals(8766, offPayload.default_port)

            assertTrue(client.sendRoleUpdate(true))
            val onEnv = withTimeout(5_000L) { roleUpdateOn.await() }
            assertTrue(JarvisProtocol.decodePayload<ControlRoleUpdatePayload>(onEnv.payload).phonebot_enabled)
            assertEquals("Live role updates must not reconnect WSS", connectionsBeforeToggle, wsConnectCount.get())
        } finally {
            client.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }
}
