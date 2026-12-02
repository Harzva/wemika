package com.wangzan101.mika.botstudio

import com.wangzan101.mika.BotStudioEditionRuntime
import com.wangzan101.mika.CurrentEdition
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.personal.A2uiApprovalRequest
import com.wangzan101.mika.core.personal.ApprovalDecision
import com.wangzan101.mika.core.personal.ConnectionState
import com.wangzan101.mika.core.personal.PersonalSessionPort
import com.wangzan101.mika.core.personal.PersonalSessionState
import com.wangzan101.mika.core.personal.SignedApprovalProof
import com.wangzan101.mika.core.remote.HttpResponse
import com.wangzan101.mika.core.remote.RemoteTask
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class BotStudioEditionPortTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun botStudioEditionSpecExposesJarvisDefaultsAndActivityDelegateFailsClosed() = runTest {
        assertTrue(CurrentEdition.isBotStudio)
        assertEquals(com.wangzan101.mika.ui.Route.Personal, CurrentEdition.rootRoute)
        val delegate = AndroidBiometricPromptDelegate(activityProvider = { null })
        val sig = SoftwareDeviceKeyBackend().createSignature()
        val req = A2uiApprovalRequest(
            approvalId = "apr-1",
            taskId = "t-1",
            botId = "b-1",
            title = "Approve",
            summary = "Run",
            riskLevel = "high",
            actionDigestSha256 = "a".repeat(64),
            workspaceRealPath = "/workspace",
            expiresAt = System.currentTimeMillis() + 60_000L,
        )
        val outcome = delegate.authenticate(sig, req)
        assertTrue(outcome is BiometricPromptDelegate.AuthOutcome.Unavailable)
    }

    @Test
    fun onRemoteTaskEndedEmitsReverseMcpCallbackOnlyForJarvisReverseMcpOwner() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("cb_tls"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val keyBackend = SoftwareDeviceKeyBackend()
        val pairingStore = PairingStore(
            dir = tempFolder.newFolder("cb_pairing"),
            cipher = BotStudioTestSupport.memoryAesCipher(),
            keyBackend = keyBackend,
        )
        val wsClient = JarvisWsClient(
            scope = scope,
            heartbeatIntervalMs = 5_000L,
            heartbeatTimeoutMs = 8_000L,
            enableE2ee = false,
        )
        val stubLocal = object : PersonalSessionPort {
            override val state: StateFlow<PersonalSessionState> = MutableStateFlow(PersonalSessionState())
            override suspend fun sendMessage(text: String, targetBotId: String?) = Unit
            override fun updateDraft(text: String) = Unit
            override suspend fun resolveApproval(approvalId: String, decision: ApprovalDecision, signedPayload: SignedApprovalProof?) = Unit
            override suspend fun emergencyStop(taskId: String?) = Unit
            override suspend fun switchMode(isolatedLocal: Boolean) = Unit
            override fun refresh() = Unit
        }
        val stubVoice = object : VoiceSource {
            override fun spec(): SpeechEngineSpec = SpeechEngineSpec.Unavailable(SpeechEngineSpec.Why.SystemGone)
            override fun start(language: String?): SpeechSession = FailedSession(SpeechFailure.Network)
        }
        val port = BotStudioSessionPort(
            local = stubLocal,
            pairingStore = pairingStore,
            wsClient = wsClient,
            signer = A2uiBiometricSigner(keyBackend, FailClosedBiometricPromptDelegate),
            viewportCache = DesktopViewportCache(),
            ssotCacheFile = File(tempFolder.newFolder("cb_cache"), "ssot-cache.json"),
            reverseMcpHandler = { HttpResponse.empty(404) },
            voiceFallback = stubVoice,
            hasRecordPermission = { false },
            scope = scope,
        )

        val callbacks = CopyOnWriteArrayList<ReverseMcpCallbackPayload>()
        val twoCallbacksDone = CompletableDeferred<Unit>()
        val onlineDone = CompletableDeferred<Unit>()
        val serverSockets = CopyOnWriteArrayList<WebSocket>()

        try {
            server.enqueue(
                MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", JarvisProtocol.JARVIS_PROTOCOL)
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = JarvisProtocol.decode<JarvisEnvelope>(text)
                            when (env.type) {
                                "control.hello" -> {
                                    webSocket.send(
                                        JarvisProtocol.encode(
                                            JarvisEnvelope(
                                                stream = JarvisProtocol.STREAM_CONTROL,
                                                priority = 0,
                                                session_epoch = 1L,
                                                seq_id = 1L,
                                                type = "control.hello_ack",
                                                payload = JarvisProtocol.encodePayload(
                                                    HelloAckPayload(
                                                        session_epoch = 1L,
                                                        seq_id = 1L,
                                                        current_seq_id = 1L,
                                                        resync_mode = "delta",
                                                        primary_bot_id = "bot-1",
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
                                "rpc.callback" -> {
                                    callbacks.add(JarvisProtocol.decodePayload(env.payload))
                                    if (callbacks.size >= 2) {
                                        twoCallbacksDone.complete(Unit)
                                    }
                                }
                            }
                        }
                    }),
            )

            wsClient.addListener(object : JarvisWsClient.Listener {
                override fun onHelloAck(ack: HelloAckPayload) {
                    onlineDone.complete(Unit)
                }
            })

            pairingStore.saveCredentials(
                PairingCredentials(
                    origin = "https://127.0.0.1:${server.port}",
                    hostLabel = "127.0.0.1:${server.port}",
                    deviceId = "device_cb",
                    bearerToken = "device_" + "44".repeat(32),
                    expiresAt = System.currentTimeMillis() + 86_400_000L,
                    spkiPin = tls.spkiPin,
                    role = PairingRole.Dual,
                    phoneBotEnabled = true,
                    desktopPhoneBotAllowed = true,
                ),
            )
            port.connectIfPaired()
            withTimeout(5_000L) { onlineDone.await() }
            assertEquals(ConnectionState.Online, port.state.value.connectionState)

            val runtime = BotStudioEditionRuntime(MikaApp()).apply {
                activeSessionPort = port
            }

            // Non-jarvis_reverse_mcp tasks must NOT emit rpc.callback.
            runtime.onRemoteTaskEnded(
                RemoteTask(id = "rt-usb", conversation = "c-usb", goal = "USB task", createdAtMs = 1L, state = null, owner = "usb"),
                TaskState.Cancelled,
            )
            runtime.onRemoteTaskEnded(
                RemoteTask(id = "rt-unowned", conversation = "c-none", goal = "None", createdAtMs = 2L, state = null, owner = null),
                TaskState.Succeeded("ignored"),
            )

            // jarvis_reverse_mcp tasks MUST emit rpc.callback.
            runtime.onRemoteTaskEnded(
                RemoteTask(id = "rt-ok", conversation = "c-1", goal = "Check inbox", createdAtMs = 3L, state = null, owner = "jarvis_reverse_mcp"),
                TaskState.Succeeded("All clear", verified = true, reviewed = true),
            )
            runtime.onRemoteTaskEnded(
                RemoteTask(id = "rt-fail", conversation = "c-2", goal = "Open app", createdAtMs = 4L, state = null, owner = "jarvis_reverse_mcp"),
                TaskState.Failed("Permission denied", FailKind.Environment),
            )

            withTimeout(5_000L) { twoCallbacksDone.await() }
            assertEquals(2, callbacks.size)
            assertEquals("rt-ok", callbacks[0].task_id)
            assertEquals("done", callbacks[0].status)
            assertEquals("All clear", callbacks[0].answer)
            assertEquals(true, callbacks[0].verified)
            assertEquals("c-1", callbacks[0].conversation)
            assertEquals("Check inbox", callbacks[0].goal)

            assertEquals("rt-fail", callbacks[1].task_id)
            assertEquals("failed", callbacks[1].status)
            assertEquals("Permission denied", callbacks[1].reason)

            // Disabling PhoneBot locally must immediately block subsequent rpc.callback emissions (Fail-Closed).
            assertTrue(port.setPhoneBotEnabled(false))
            val emittedAfterPause = port.notifyReverseMcpTaskEnded(
                RemoteTask(id = "rt-blocked", conversation = "c-3", goal = "Blocked", createdAtMs = 5L, state = null, owner = "jarvis_reverse_mcp"),
                TaskState.Succeeded("Should not emit"),
            )
            assertEquals(false, emittedAfterPause)
        } finally {
            wsClient.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }
}
