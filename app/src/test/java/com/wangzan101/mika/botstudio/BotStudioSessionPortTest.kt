package com.wangzan101.mika.botstudio

import com.wangzan101.mika.core.personal.A2uiApprovalRequest
import com.wangzan101.mika.core.personal.ApprovalDecision
import com.wangzan101.mika.core.personal.ConnectionState
import com.wangzan101.mika.core.personal.PersonalMessage
import com.wangzan101.mika.core.personal.PersonalSessionPort
import com.wangzan101.mika.core.personal.PersonalSessionState
import com.wangzan101.mika.core.personal.SignedApprovalProof
import com.wangzan101.mika.core.remote.HttpResponse
import com.wangzan101.mika.voice.FailedSession
import com.wangzan101.mika.voice.SpeechEngineSpec
import com.wangzan101.mika.voice.SpeechFailure
import com.wangzan101.mika.voice.SpeechSession
import com.wangzan101.mika.voice.VoiceSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.Signature
import java.util.concurrent.CopyOnWriteArrayList

class BotStudioSessionPortTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class StubLocalPort : PersonalSessionPort {
        private val _state = MutableStateFlow(
            PersonalSessionState(
                messages = listOf(PersonalMessage("local-1", "assistant", "Local isolated reply", 100L)),
                connectionState = ConnectionState.Offline,
                hostLabel = "Local",
                isLocalIsolatedMode = true,
            ),
        )
        override val state: StateFlow<PersonalSessionState> = _state.asStateFlow()
        val sentMessages = mutableListOf<String>()

        override suspend fun sendMessage(text: String, targetBotId: String?) {
            sentMessages.add(text)
            _state.value = _state.value.copy(
                messages = _state.value.messages + PersonalMessage("local-${sentMessages.size}", "user", text, 200L),
            )
        }

        override fun updateDraft(text: String) {
            _state.value = _state.value.copy(draftText = text)
        }

        override suspend fun resolveApproval(approvalId: String, decision: ApprovalDecision, signedPayload: SignedApprovalProof?) = Unit
        override suspend fun emergencyStop(taskId: String?) = Unit
        override suspend fun switchMode(isolatedLocal: Boolean) = Unit
        override fun refresh() = Unit
    }

    private val stubVoice = object : VoiceSource {
        override fun spec(): SpeechEngineSpec = SpeechEngineSpec.Unavailable(SpeechEngineSpec.Why.SystemGone)
        override fun start(language: String?): SpeechSession = FailedSession(SpeechFailure.Network)
    }

    private suspend fun awaitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(15L)
            }
        }
    }

    @Test
    fun hydratesSsotNeverReplaysOfflineDraftAndSwitchesIsolatedLocalModeWithoutMerging() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("ssot_tls"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val local = StubLocalPort()
        val keyBackend = SoftwareDeviceKeyBackend()
        val pairingStore = PairingStore(
            dir = tempFolder.newFolder("ssot_pairing"),
            cipher = BotStudioTestSupport.memoryAesCipher(),
            keyBackend = keyBackend,
        )
        val wsClient = JarvisWsClient(scope = scope, heartbeatIntervalMs = 5_000L, heartbeatTimeoutMs = 8_000L, enableE2ee = false)
        val signer = A2uiBiometricSigner(
            keyBackend,
            object : BiometricPromptDelegate {
                override suspend fun authenticate(signature: Signature, request: A2uiApprovalRequest) =
                    BiometricPromptDelegate.AuthOutcome.Authenticated(signature)
            },
        )
        val cacheFile = File(tempFolder.newFolder("ssot_cache"), "ssot-cache.json")
        val port = BotStudioSessionPort(
            local = local,
            pairingStore = pairingStore,
            wsClient = wsClient,
            signer = signer,
            viewportCache = DesktopViewportCache(),
            ssotCacheFile = cacheFile,
            reverseMcpHandler = { HttpResponse.empty(404) },
            voiceFallback = stubVoice,
            hasRecordPermission = { false },
            scope = scope,
        )

        val receivedEnvelopes = CopyOnWriteArrayList<JarvisEnvelope>()
        val estopSeen = CompletableDeferred<JarvisEnvelope>()
        val approvalResolveSeen = CompletableDeferred<JarvisEnvelope>()
        val serverSockets = CopyOnWriteArrayList<WebSocket>()

        try {
            val futureExp = System.currentTimeMillis() + 120_000L
            val digest = "b".repeat(64)
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            receivedEnvelopes.add(env)
                            when (env.type) {
                                "control.hello" -> {
                                    webSocket.send(
                                        JarvisProtocol.encode(
                                            JarvisEnvelope(
                                                stream = "control",
                                                priority = 0,
                                                session_epoch = 2L,
                                                seq_id = 1L,
                                                type = "control.hello_ack",
                                                payload = JarvisProtocol.encodePayload(
                                                    HelloAckPayload(session_epoch = 2L, seq_id = 1L, current_seq_id = 1L, resync_mode = "snapshot", primary_bot_id = "bot-local"),
                                                ),
                                            ),
                                        ),
                                    )
                                    val snap = SnapshotResyncPayload(
                                        session_epoch = 2L,
                                        seq_id = 5L,
                                        primary_bot_id = "bot-local",
                                        bots = listOf(
                                            RosterBotDto(id = "bot-local", name = "MainBot", hostId = "mac-1", hostLabel = "Mac Studio", executionLocation = "local", isPrimary = true, executorKind = "local"),
                                            RosterBotDto(id = "bot-node", name = "GpuNode", hostId = "linux-1", hostLabel = "4090 Node", executionLocation = "node", isPrimary = false, executorKind = "remote"),
                                        ),
                                        messages = mapOf(
                                            "bot-local" to listOf(
                                                DesktopMessageDto(id = "m1", role = "bot", text = "Desktop SSOT Ready", ts = 1000L),
                                            ),
                                        ),
                                        active_tasks = listOf(
                                            DesktopTaskDto(task_id = "t-done", stream_id = "t-done", bot_id = "bot-local", status = "done", created_at = 900L),
                                            DesktopTaskDto(task_id = "t-cancel", stream_id = "t-cancel", bot_id = "bot-node", status = "canceled", created_at = 950L),
                                        ),
                                        pending_approvals = listOf(
                                            ApprovalRequestDto(
                                                approval_id = "apr-1",
                                                task_id = "t-1",
                                                bot_id = "bot-local",
                                                title = "Approve Write",
                                                summary = "Write file",
                                                risk_level = "high",
                                                action_digest_sha256 = digest,
                                                workspace_real_path = "/Users/mac/proj",
                                                expires_at = futureExp,
                                            ),
                                        ),
                                    )
                                    webSocket.send(
                                        JarvisProtocol.encode(
                                            JarvisEnvelope(
                                                stream = "control",
                                                priority = 0,
                                                session_epoch = 2L,
                                                seq_id = 5L,
                                                type = "control.snapshot_resync",
                                                payload = JarvisProtocol.encodePayload(snap),
                                            ),
                                        ),
                                    )
                                }
                                "control.estop" -> estopSeen.complete(env)
                                "approval.resolve" -> approvalResolveSeen.complete(env)
                            }
                        }
                    }),
            )

            // Offline single draft: sendMessage while Offline keeps draftText and MUST NOT queue/replay!
            port.sendMessage("offline unsent draft")
            awaitUntil { port.state.value.draftText == "offline unsent draft" }
            assertEquals(ConnectionState.Offline, port.state.value.connectionState)

            // Save pairing credentials and connect.
            val creds = PairingCredentials(
                origin = "https://127.0.0.1:${server.port}",
                hostLabel = "127.0.0.1:${server.port}",
                deviceId = "device_ssot",
                bearerToken = "device_" + "99".repeat(32),
                expiresAt = System.currentTimeMillis() + 86_400_000L,
                spkiPin = tls.spkiPin,
            )
            pairingStore.saveCredentials(creds)
            port.connectIfPaired()

            awaitUntil {
                port.state.value.connectionState == ConnectionState.Online &&
                    port.state.value.bots.size == 2 &&
                    port.state.value.pendingApprovals.size == 1
            }

            // Offline draft stays in draftText and was NEVER auto-sent over WebSocket!
            assertEquals("offline unsent draft", port.state.value.draftText)
            assertFalse(receivedEnvelopes.any { it.type == "chat.send" })

            // Verify normalized task statuses & 45-bot host grouping.
            val st = port.state.value
            assertEquals("Desktop SSOT Ready", st.messages.single().text)
            assertEquals("assistant", st.messages.single().role)
            assertEquals("completed", st.tasks.first { it.id == "t-done" }.status)
            assertEquals("cancelled", st.tasks.first { it.id == "t-cancel" }.status)
            assertTrue(st.bots.first { it.id == "bot-node" }.isRemoteNode)
            assertTrue(cacheFile.exists())

            // @Bot mention dispatch preserves target_bot_id = null so Desktop routes @GpuNode.
            port.sendMessage("@GpuNode run diagnostics")
            awaitUntil { receivedEnvelopes.any { it.type == "chat.send" } }
            val chatEnv = receivedEnvelopes.last { it.type == "chat.send" }
            val chatPayload = JarvisProtocol.decodePayload<ChatSendPayload>(chatEnv.payload)
            assertNull(chatPayload.target_bot_id)
            assertEquals("@GpuNode run diagnostics", chatPayload.text)
            assertTrue(UuidV7.isValid(chatEnv.client_mutation_id))

            // P0 emergency stop.
            port.emergencyStop()
            val estop = withTimeout(3_000L) { estopSeen.await() }
            assertEquals(JarvisProtocol.PRIORITY_P0, estop.priority)

            // Signed A2UI approval resolve.
            port.resolveApproval("apr-1", ApprovalDecision.Approve)
            val resolvedEnv = withTimeout(3_000L) { approvalResolveSeen.await() }
            val resolvedPayload = JarvisProtocol.decodePayload<ApprovalResolvePayload>(resolvedEnv.payload)
            assertEquals("apr-1", resolvedPayload.approval_id)
            assertEquals("approve", resolvedPayload.decision)
            assertEquals("device_ssot", resolvedPayload.device_id)
            assertNotNull(resolvedPayload.signature_b64)

            // Switch to isolated Local Mode: zero dual-brain merge!
            port.switchMode(true)
            awaitUntil { port.state.value.isLocalIsolatedMode }
            assertEquals("Local isolated reply", port.state.value.messages.single().text)
            assertEquals(ConnectionState.Offline, port.state.value.connectionState)
            port.sendMessage("local-only prompt")
            assertEquals(listOf("local-only prompt"), local.sentMessages)
        } finally {
            wsClient.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun marksLiveTurnsAsUnknownOutcomeOnHeartbeatTimeoutAndTurnUnknownOutcome() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("uo_tls"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val local = StubLocalPort()
        val keyBackend = SoftwareDeviceKeyBackend()
        val pairingStore = PairingStore(
            dir = tempFolder.newFolder("uo_pairing"),
            cipher = BotStudioTestSupport.memoryAesCipher(),
            keyBackend = keyBackend,
        )
        val wsClient = JarvisWsClient(
            scope = scope,
            heartbeatIntervalMs = 40L,
            heartbeatTimeoutMs = 130L,
            enableE2ee = false,
            reconnectDelay = { delay(5_000L) },
        )
        val port = BotStudioSessionPort(
            local = local,
            pairingStore = pairingStore,
            wsClient = wsClient,
            signer = A2uiBiometricSigner(keyBackend, FailClosedBiometricPromptDelegate),
            viewportCache = DesktopViewportCache(),
            ssotCacheFile = File(tempFolder.newFolder("uo_cache"), "ssot-cache.json"),
            reverseMcpHandler = { HttpResponse.empty(404) },
            voiceFallback = stubVoice,
            hasRecordPermission = { false },
            scope = scope,
        )

        val serverSockets = CopyOnWriteArrayList<okhttp3.WebSocket>()
        try {
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            if (env.type == "control.hello") {
                                webSocket.send(
                                    JarvisProtocol.encode(
                                        JarvisEnvelope(
                                            stream = "control",
                                            priority = 0,
                                            session_epoch = 1L,
                                            seq_id = 1L,
                                            type = "control.hello_ack",
                                            payload = JarvisProtocol.encodePayload(
                                                HelloAckPayload(session_epoch = 1L, seq_id = 1L, current_seq_id = 1L, resync_mode = "snapshot", primary_bot_id = "bot-1"),
                                            ),
                                        ),
                                    ),
                                )
                                webSocket.send(
                                    JarvisProtocol.encode(
                                        JarvisEnvelope(
                                            stream = "control",
                                            priority = 0,
                                            session_epoch = 1L,
                                            seq_id = 2L,
                                            type = "control.snapshot_resync",
                                            payload = JarvisProtocol.encodePayload(
                                                SnapshotResyncPayload(
                                                    session_epoch = 1L,
                                                    seq_id = 2L,
                                                    primary_bot_id = "bot-1",
                                                    active_tasks = listOf(
                                                        DesktopTaskDto(task_id = "live-task-1", stream_id = "live-task-1", bot_id = "bot-1", status = "running"),
                                                    ),
                                                ),
                                            ),
                                        ),
                                    ),
                                )
                            }
                            // Drop pings -> triggers HeartbeatTimeout!
                        }
                    }),
            )

            pairingStore.saveCredentials(
                PairingCredentials(
                    origin = "https://127.0.0.1:${server.port}",
                    hostLabel = "127.0.0.1:${server.port}",
                    deviceId = "device_uo",
                    bearerToken = "device_" + "55".repeat(32),
                    expiresAt = System.currentTimeMillis() + 86_400_000L,
                    spkiPin = tls.spkiPin,
                ),
            )
            port.connectIfPaired()

            awaitUntil { port.state.value.connectionState == ConnectionState.Online && port.state.value.tasks.size == 1 }
            // Wait for >130ms heartbeat miss to mark live-task-1 as unknown_outcome.
            awaitUntil {
                port.state.value.isUnknownOutcome &&
                    "live-task-1" in port.state.value.unknownOutcomeTaskIds
            }
            val interruptedTask = port.state.value.tasks.first { it.id == "live-task-1" }
            assertEquals("unknown_outcome", interruptedTask.status)
            assertFalse(port.state.value.isBusy)
        } finally {
            wsClient.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun globalEmergencyStopSendsNullBotIdAndRefreshPreservesReverseMcpCapability() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("estop_tls"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val local = StubLocalPort()
        val keyBackend = SoftwareDeviceKeyBackend()
        val pairingStore = PairingStore(
            dir = tempFolder.newFolder("estop_pairing"),
            cipher = BotStudioTestSupport.memoryAesCipher(),
            keyBackend = keyBackend,
        )
        val wsClient = JarvisWsClient(
            scope = scope,
            packageName = "com.botstudio.mobile",
            defaultMcpPort = 8766,
            heartbeatIntervalMs = 5_000L,
            heartbeatTimeoutMs = 8_000L,
            enableE2ee = false,
        )
        val port = BotStudioSessionPort(
            local = local,
            pairingStore = pairingStore,
            wsClient = wsClient,
            signer = A2uiBiometricSigner(keyBackend, FailClosedBiometricPromptDelegate),
            viewportCache = DesktopViewportCache(),
            ssotCacheFile = File(tempFolder.newFolder("estop_cache"), "ssot-cache.json"),
            reverseMcpHandler = { HttpResponse.empty(404) },
            voiceFallback = stubVoice,
            hasRecordPermission = { false },
            scope = scope,
        )

        val receivedEnvelopes = CopyOnWriteArrayList<JarvisEnvelope>()
        val estopGlobalSeen = CompletableDeferred<JarvisEnvelope>()
        val estopScopedSeen = CompletableDeferred<JarvisEnvelope>()
        val refreshHelloSeen = CompletableDeferred<JarvisEnvelope>()
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        var helloCount = 0

        try {
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            receivedEnvelopes.add(env)
                            when (env.type) {
                                "control.hello" -> {
                                    helloCount++
                                    if (helloCount == 1) {
                                        webSocket.send(
                                            JarvisProtocol.encode(
                                                JarvisEnvelope(
                                                    stream = "control",
                                                    priority = 0,
                                                    session_epoch = 1L,
                                                    seq_id = 1L,
                                                    type = "control.hello_ack",
                                                    payload = JarvisProtocol.encodePayload(
                                                        HelloAckPayload(
                                                            session_epoch = 1L,
                                                            seq_id = 1L,
                                                            current_seq_id = 1L,
                                                            resync_mode = "snapshot",
                                                            primary_bot_id = "bot-local-1",
                                                        ),
                                                    ),
                                                ),
                                            ),
                                        )
                                        webSocket.send(
                                            JarvisProtocol.encode(
                                                JarvisEnvelope(
                                                    stream = "control",
                                                    priority = 0,
                                                    session_epoch = 1L,
                                                    seq_id = 2L,
                                                    type = "control.snapshot_resync",
                                                    payload = JarvisProtocol.encodePayload(
                                                        SnapshotResyncPayload(
                                                            session_epoch = 1L,
                                                            seq_id = 2L,
                                                            primary_bot_id = "bot-local-1",
                                                            bots = listOf(
                                                                RosterBotDto(id = "bot-local-1", name = "Main", isPrimary = true),
                                                                RosterBotDto(id = "bot-node-1", name = "GpuNode", executionLocation = "node", executorKind = "remote"),
                                                            ),
                                                            active_tasks = listOf(
                                                                DesktopTaskDto(
                                                                    task_id = "t-node-1",
                                                                    stream_id = "t-node-1",
                                                                    bot_id = "bot-node-1",
                                                                    executor_kind = "remote",
                                                                    status = "running",
                                                                ),
                                                            ),
                                                        ),
                                                    ),
                                                ),
                                            ),
                                        )
                                    } else {
                                        refreshHelloSeen.complete(env)
                                    }
                                }
                                "control.estop" -> {
                                    val p = JarvisProtocol.decodePayload<EstopPayload>(env.payload)
                                    if (p.task_id == null) {
                                        estopGlobalSeen.complete(env)
                                    } else {
                                        estopScopedSeen.complete(env)
                                    }
                                }
                            }
                        }
                    }),
            )

            pairingStore.saveCredentials(
                PairingCredentials(
                    origin = "https://127.0.0.1:${server.port}",
                    hostLabel = "127.0.0.1:${server.port}",
                    deviceId = "device_estop",
                    bearerToken = "device_" + "66".repeat(32),
                    expiresAt = System.currentTimeMillis() + 86_400_000L,
                    spkiPin = tls.spkiPin,
                ),
            )
            port.connectIfPaired()
            awaitUntil {
                port.state.value.connectionState == ConnectionState.Online &&
                    port.state.value.activeBotId == "bot-local-1" &&
                    port.state.value.tasks.any { it.id == "t-node-1" }
            }

            // 1. Global emergencyStop(null) MUST send bot_id=null and task_id=null so bot-node-1 tasks also halt.
            port.emergencyStop(null)
            val globalEstop = withTimeout(3_000L) { estopGlobalSeen.await() }
            val globalPayload = JarvisProtocol.decodePayload<EstopPayload>(globalEstop.payload)
            assertNull(globalPayload.bot_id)
            assertNull(globalPayload.task_id)

            // 2. Task-scoped emergencyStop("t-node-1") includes the owning bot_id ("bot-node-1").
            port.emergencyStop("t-node-1")
            val scopedEstop = withTimeout(3_000L) { estopScopedSeen.await() }
            val scopedPayload = JarvisProtocol.decodePayload<EstopPayload>(scopedEstop.payload)
            assertEquals("bot-node-1", scopedPayload.bot_id)
            assertEquals("t-node-1", scopedPayload.task_id)

            // 3. refresh() while Online preserves reverse_mcp package_name and default_port.
            port.refresh()
            val refreshedHello = withTimeout(3_000L) { refreshHelloSeen.await() }
            val helloPayload = JarvisProtocol.decodePayload<ControlHelloPayload>(refreshedHello.payload)
            assertNotNull(helloPayload.reverse_mcp)
            assertTrue(helloPayload.reverse_mcp!!.enabled)
            assertEquals("com.botstudio.mobile", helloPayload.reverse_mcp!!.package_name)
            assertEquals(8766, helloPayload.reverse_mcp!!.default_port)
        } finally {
            wsClient.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun suspendPortMethodsRejectCoroutineWithReverseMcpContextAcrossThreads() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val local = StubLocalPort()
        val keyBackend = SoftwareDeviceKeyBackend()
        val pairingStore = PairingStore(
            dir = tempFolder.newFolder("reent_pairing"),
            cipher = BotStudioTestSupport.memoryAesCipher(),
            keyBackend = keyBackend,
        )
        val wsClient = JarvisWsClient(scope = scope, enableE2ee = false)
        val port = BotStudioSessionPort(
            local = local,
            pairingStore = pairingStore,
            wsClient = wsClient,
            signer = A2uiBiometricSigner(keyBackend, FailClosedBiometricPromptDelegate),
            viewportCache = DesktopViewportCache(),
            ssotCacheFile = File(tempFolder.newFolder("reent_cache"), "ssot-cache.json"),
            reverseMcpHandler = { HttpResponse.empty(404) },
            voiceFallback = stubVoice,
            hasRecordPermission = { false },
            scope = scope,
        )
        try {
            val thrown = kotlinx.coroutines.withContext(Dispatchers.Default + ReverseMcpBridge.ReverseMcpContext()) {
                assertFalse(ReverseMcpBridge.isReentrancyActiveSync())
                assertTrue(ReverseMcpBridge.isReentrancyActive())
                runCatching { port.sendMessage("should be blocked") }.exceptionOrNull()
            }
            assertTrue(
                "Expected REVERSE_MCP_REENTRANT_REJECTED IllegalStateException, got $thrown",
                thrown is IllegalStateException && thrown.message?.contains("REVERSE_MCP_REENTRANT_REJECTED") == true,
            )
        } finally {
            wsClient.stop()
            scope.cancel()
        }
    }

    @Test
    fun workspaceScopeDeniedRemovesOptimisticMessageWithoutMarkingUnknownOutcomeAndTaskCancelAckUpdatesTask() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("f4_f6_tls"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val local = StubLocalPort()
        val keyBackend = SoftwareDeviceKeyBackend()
        val pairingStore = PairingStore(
            dir = tempFolder.newFolder("f4_f6_pairing"),
            cipher = BotStudioTestSupport.memoryAesCipher(),
            keyBackend = keyBackend,
        )
        val wsClient = JarvisWsClient(scope = scope, heartbeatIntervalMs = 5_000L, heartbeatTimeoutMs = 8_000L, enableE2ee = false)
        val port = BotStudioSessionPort(
            local = local,
            pairingStore = pairingStore,
            wsClient = wsClient,
            signer = A2uiBiometricSigner(keyBackend, FailClosedBiometricPromptDelegate),
            viewportCache = DesktopViewportCache(),
            ssotCacheFile = File(tempFolder.newFolder("f4_f6_cache"), "ssot-cache.json"),
            reverseMcpHandler = { HttpResponse.empty(404) },
            voiceFallback = stubVoice,
            hasRecordPermission = { false },
            scope = scope,
        )
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        val serverSocketReady = CompletableDeferred<WebSocket>()

        try {
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            when (env.type) {
                                "control.hello" -> {
                                    webSocket.send(
                                        JarvisProtocol.encode(
                                            JarvisEnvelope(
                                                stream = "control",
                                                priority = 0,
                                                session_epoch = 1L,
                                                seq_id = null,
                                                type = "control.hello_ack",
                                                payload = JarvisProtocol.encodePayload(
                                                    HelloAckPayload(session_epoch = 1L, seq_id = 1L, current_seq_id = 1L, resync_mode = "snapshot", primary_bot_id = "bot-1"),
                                                ),
                                            ),
                                        ),
                                    )
                                    webSocket.send(
                                        JarvisProtocol.encode(
                                            JarvisEnvelope(
                                                stream = "control",
                                                priority = 0,
                                                session_epoch = 1L,
                                                seq_id = 1L,
                                                type = "control.snapshot_resync",
                                                payload = JarvisProtocol.encodePayload(
                                                    SnapshotResyncPayload(
                                                        session_epoch = 1L,
                                                        seq_id = 1L,
                                                        primary_bot_id = "bot-1",
                                                        bots = listOf(RosterBotDto(id = "bot-1", name = "Main", isPrimary = true)),
                                                    ),
                                                ),
                                            ),
                                        ),
                                    )
                                    serverSocketReady.complete(webSocket)
                                }
                                "chat.send" -> {
                                    webSocket.send(
                                        JarvisProtocol.encode(
                                            JarvisEnvelope(
                                                stream = "control",
                                                priority = 0,
                                                session_epoch = 1L,
                                                seq_id = null,
                                                client_mutation_id = env.client_mutation_id,
                                                type = "control.error",
                                                payload = JarvisProtocol.encodePayload(
                                                    ControlErrorPayload(
                                                        code = "WORKSPACE_SCOPE_DENIED",
                                                        message = "Target path escapes bound workspace.",
                                                    ),
                                                ),
                                            ),
                                        ),
                                    )
                                }
                            }
                        }
                    }),
            )

            pairingStore.saveCredentials(
                PairingCredentials(
                    origin = "https://127.0.0.1:${server.port}",
                    hostLabel = "127.0.0.1:${server.port}",
                    deviceId = "device_f4_f6",
                    bearerToken = "device_" + "aa".repeat(32),
                    expiresAt = System.currentTimeMillis() + 86_400_000L,
                    spkiPin = tls.spkiPin,
                ),
            )
            port.connectIfPaired()
            awaitUntil { port.state.value.connectionState == ConnectionState.Online }

            // F4: WORKSPACE_SCOPE_DENIED must NOT set isUnknownOutcome and MUST remove rejected optimistic message
            port.sendMessage("read /etc/passwd")
            awaitUntil { port.state.value.errorSystemType == "WORKSPACE_SCOPE_DENIED" }
            assertFalse(port.state.value.isUnknownOutcome)
            assertTrue(port.state.value.unknownOutcomeTaskIds.isEmpty())
            assertFalse(port.state.value.messages.any { it.text == "read /etc/passwd" })
            assertFalse(port.state.value.isBusy)

            // F6: control.task_cancel_ack updates task to terminal "cancelled", and unknown_outcome sets unknownOutcomeTaskIds
            val sock = serverSocketReady.await()
            sock.send(
                JarvisProtocol.encode(
                    JarvisEnvelope(
                        stream = "agui",
                        priority = 2,
                        session_epoch = 1L,
                        seq_id = 2L,
                        type = "agui.event",
                        payload = JarvisProtocol.encodePayload(
                            DesktopTaskDto(task_id = "task_1", stream_id = "task_1", bot_id = "bot-1", status = "running"),
                        ).let { base ->
                            kotlinx.serialization.json.JsonObject(
                                base + ("kind" to kotlinx.serialization.json.JsonPrimitive("task.accepted")),
                            )
                        },
                    ),
                ),
            )
            awaitUntil { port.state.value.tasks.any { it.id == "task_1" && it.status == "running" } }

            sock.send(
                JarvisProtocol.encode(
                    JarvisEnvelope(
                        stream = "control",
                        priority = 0,
                        session_epoch = 1L,
                        seq_id = 3L,
                        type = "control.task_cancel_ack",
                        payload = JarvisProtocol.encodePayload(
                            TaskCancelAckPayload(ok = true, task_id = "task_1", bot_id = "bot-1", status = "canceled"),
                        ),
                    ),
                ),
            )
            awaitUntil { port.state.value.tasks.any { it.id == "task_1" && it.status == "cancelled" } }
            val canceledTask = port.state.value.tasks.first { it.id == "task_1" }
            assertTrue(canceledTask.terminal)
            assertFalse(port.state.value.isBusy)

            sock.send(
                JarvisProtocol.encode(
                    JarvisEnvelope(
                        stream = "agui",
                        priority = 2,
                        session_epoch = 1L,
                        seq_id = 4L,
                        type = "agui.event",
                        payload = JarvisProtocol.encodePayload(
                            DesktopTaskDto(task_id = "task_2", stream_id = "task_2", bot_id = "bot-1", status = "running"),
                        ).let { base ->
                            kotlinx.serialization.json.JsonObject(
                                base + ("kind" to kotlinx.serialization.json.JsonPrimitive("task.accepted")),
                            )
                        },
                    ),
                ),
            )
            awaitUntil { port.state.value.tasks.any { it.id == "task_2" && it.status == "running" } }

            sock.send(
                JarvisProtocol.encode(
                    JarvisEnvelope(
                        stream = "control",
                        priority = 0,
                        session_epoch = 1L,
                        seq_id = 5L,
                        type = "control.task_cancel_ack",
                        payload = JarvisProtocol.encodePayload(
                            TaskCancelAckPayload(ok = false, task_id = "task_2", bot_id = "bot-1", status = "unknown_outcome"),
                        ),
                    ),
                ),
            )
            awaitUntil {
                port.state.value.isUnknownOutcome &&
                    "task_2" in port.state.value.unknownOutcomeTaskIds &&
                    port.state.value.tasks.any { it.id == "task_2" && it.status == BotStudioSessionPort.STATUS_UNKNOWN_OUTCOME }
            }
            assertFalse(port.state.value.isBusy)
        } finally {
            wsClient.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }
}
