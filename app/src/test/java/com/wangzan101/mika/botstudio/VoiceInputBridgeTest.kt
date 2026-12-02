package com.wangzan101.mika.botstudio

import com.wangzan101.mika.core.personal.ConnectionState
import com.wangzan101.mika.voice.FailedSession
import com.wangzan101.mika.voice.SpeechEngineSpec
import com.wangzan101.mika.voice.SpeechEvent
import com.wangzan101.mika.voice.SpeechFailure
import com.wangzan101.mika.voice.SpeechSession
import com.wangzan101.mika.voice.StreamingRecorder
import com.wangzan101.mika.voice.VoiceSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList

class VoiceInputBridgeTest {
    @get:Rule
    val tempFolder = TemporaryFolder()
    private class FakeRecorder : StreamingRecorder {
        private val ch = Channel<ShortArray>(16)
        override val chunks: ReceiveChannel<ShortArray> = ch
        private val _level = MutableStateFlow(0.5f)
        override val level: StateFlow<Float> = _level

        override fun start(): Boolean {
            ch.trySend(ShortArray(800) { 123 })
            return true
        }

        override fun stop(): ShortArray {
            ch.close()
            return ShortArray(0)
        }

        override fun cancel() {
            ch.close()
        }
    }

    @Test
    fun onlineVoiceStreamsPcmChunksOverStreamAAndReceivesTranscript() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sentFrames = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        var fallbackUsed = false
        val fallback = object : VoiceSource {
            override fun spec(): SpeechEngineSpec = SpeechEngineSpec.System(onDevice = true)
            override fun start(language: String?): SpeechSession {
                fallbackUsed = true
                return FailedSession(SpeechFailure.Network)
            }
        }

        lateinit var bridge: VoiceInputBridge
        bridge = VoiceInputBridge(
            isOnline = { true },
            activeBotId = { "bot-main" },
            sendFrame = { _, type, payload, _ ->
                sentFrames.add(type to payload)
                when (type) {
                    "audio.start" -> {
                        val audioId = (payload["audio_id"] as kotlinx.serialization.json.JsonPrimitive).content
                        bridge.handleEnvelope(
                            JarvisEnvelope(
                                stream = JarvisProtocol.STREAM_AUDIO,
                                priority = 2,
                                type = "audio.started",
                                payload = buildJsonObject { put("audio_id", audioId) },
                            ),
                        )
                    }
                    "audio.stop" -> {
                        val audioId = (payload["audio_id"] as kotlinx.serialization.json.JsonPrimitive).content
                        bridge.handleEnvelope(
                            JarvisEnvelope(
                                stream = JarvisProtocol.STREAM_AUDIO,
                                priority = 2,
                                type = "audio.transcript",
                                payload = buildJsonObject {
                                    put("audio_id", audioId)
                                    put("bot_id", "bot-main")
                                    put("text", "Open Bot Studio")
                                    put("is_final", true)
                                },
                            ),
                        )
                    }
                }
                true
            },
            hasRecordPermission = { true },
            offlineFallback = fallback,
            recorderFactory = { FakeRecorder() },
            scope = scope,
        )

        try {
            val session = bridge.start()
            val collected = mutableListOf<SpeechEvent>()
            val collectJob = launch { session.events.toList(collected) }
            // Wait briefly for start + chunk to be sent, then release.
            withTimeout(3_000L) {
                while (sentFrames.none { it.first == "audio.chunk" }) {
                    kotlinx.coroutines.delay(10L)
                }
                session.release()
                collectJob.join()
            }
            assertTrue(!fallbackUsed)
            assertEquals("audio.start", sentFrames[0].first)
            assertTrue(sentFrames.any { it.first == "audio.chunk" })
            assertTrue(sentFrames.any { it.first == "audio.stop" })
            assertEquals(SpeechEvent.Final("Open Bot Studio"), collected.last())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun offlineVoiceFallsBackToOfflineVoiceSource() {
        var fallbackStarted = false
        val fallback = object : VoiceSource {
            override fun spec(): SpeechEngineSpec = SpeechEngineSpec.System(onDevice = true)
            override fun start(language: String?): SpeechSession {
                fallbackStarted = true
                return FailedSession(SpeechFailure.Unavailable(SpeechEngineSpec.Why.SystemGone))
            }
        }
        val bridge = VoiceInputBridge(
            isOnline = { false },
            activeBotId = { null },
            sendFrame = { _, _, _, _ -> false },
            hasRecordPermission = { true },
            offlineFallback = fallback,
        )
        assertTrue(bridge.spec() is SpeechEngineSpec.System)
        bridge.start("en-US")
        assertTrue(fallbackStarted)
    }

    @Test
    fun streams25ChunkBurstInterleavedWithViewportAcksOverLiveJarvisWsClientWithoutDrops() = runBlocking {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("voice_ws"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wsClient = JarvisWsClient(
            scope = scope,
            heartbeatIntervalMs = 5_000L,
            heartbeatTimeoutMs = 8_000L,
            enableE2ee = false,
        )
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        val receivedAudioTypes = CopyOnWriteArrayList<String>()
        val receivedChunkSeqs = CopyOnWriteArrayList<Int>()
        val receivedViewportAcks = CopyOnWriteArrayList<String>()
        val allChunksReceived = CompletableDeferred<Unit>()
        val onlineSignal = CompletableDeferred<Unit>()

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
                                                priority = JarvisProtocol.PRIORITY_P0,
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
                                                    ),
                                                ),
                                            ),
                                        ),
                                    )
                                }
                                "audio.start" -> {
                                    receivedAudioTypes.add("audio.start")
                                    val audioId = (env.payload["audio_id"] as JsonPrimitive).content
                                    webSocket.send(
                                        JarvisProtocol.encode(
                                            JarvisEnvelope(
                                                stream = JarvisProtocol.STREAM_AUDIO,
                                                priority = JarvisProtocol.PRIORITY_P2,
                                                type = "audio.started",
                                                payload = buildJsonObject { put("audio_id", audioId) },
                                            ),
                                        ),
                                    )
                                }
                                "audio.chunk" -> {
                                    receivedAudioTypes.add("audio.chunk")
                                    val parsed = JarvisProtocol.decodePayload<AudioChunkPayload>(env.payload)
                                    receivedChunkSeqs.add(parsed.seq)
                                    if (receivedChunkSeqs.size >= 25) {
                                        allChunksReceived.complete(Unit)
                                    }
                                }
                                "audio.stop" -> {
                                    receivedAudioTypes.add("audio.stop")
                                    val audioId = (env.payload["audio_id"] as JsonPrimitive).content
                                    webSocket.send(
                                        JarvisProtocol.encode(
                                            JarvisEnvelope(
                                                stream = JarvisProtocol.STREAM_AUDIO,
                                                priority = JarvisProtocol.PRIORITY_P2,
                                                type = "audio.transcript",
                                                payload = JarvisProtocol.encodePayload(
                                                    AudioTranscriptPayload(
                                                        audio_id = audioId,
                                                        bot_id = "bot-1",
                                                        text = "25 chunks intact",
                                                        is_final = true,
                                                    ),
                                                ),
                                            ),
                                        ),
                                    )
                                }
                                "viewport.ack" -> {
                                    val frameId = (env.payload["frame_id"] as JsonPrimitive).content
                                    receivedViewportAcks.add(frameId)
                                }
                            }
                        }
                    }),
            )

            lateinit var bridge: VoiceInputBridge
            wsClient.addListener(object : JarvisWsClient.Listener {
                override fun onHelloAck(ack: HelloAckPayload) {
                    onlineSignal.complete(Unit)
                }

                override fun onEnvelope(envelope: JarvisEnvelope) {
                    if (envelope.stream == JarvisProtocol.STREAM_AUDIO) {
                        bridge.handleEnvelope(envelope)
                    }
                }
            })

            val burstRecorder = object : StreamingRecorder {
                private val ch = Channel<ShortArray>(64)
                override val chunks: ReceiveChannel<ShortArray> = ch
                override val level: StateFlow<Float> = MutableStateFlow(0.6f)

                override fun start(): Boolean {
                    repeat(25) { idx ->
                        check(ch.trySend(ShortArray(800) { idx.toShort() }).isSuccess)
                    }
                    return true
                }

                override fun stop(): ShortArray {
                    ch.close()
                    return ShortArray(0)
                }

                override fun cancel() {
                    ch.close()
                }
            }

            bridge = VoiceInputBridge(
                isOnline = { wsClient.connectionState.value == ConnectionState.Online },
                activeBotId = { "bot-1" },
                sendFrame = { stream, type, payload, priority ->
                    if (type == "audio.chunk") {
                        val seq = (payload["seq"] as JsonPrimitive).content.toInt()
                        if (seq % 2 == 0) {
                            wsClient.enqueue(
                                stream = JarvisProtocol.STREAM_VIEWPORT,
                                type = "viewport.ack",
                                payload = buildJsonObject { put("frame_id", "vf_interleaved_$seq") },
                                priority = JarvisProtocol.PRIORITY_P3,
                                coalesceKey = "viewport.ack:vf_interleaved_$seq",
                            )
                        }
                    }
                    wsClient.enqueue(stream = stream, type = type, payload = payload, priority = priority)
                },
                hasRecordPermission = { true },
                offlineFallback = object : VoiceSource {
                    override fun spec(): SpeechEngineSpec = SpeechEngineSpec.System(onDevice = true)
                    override fun start(language: String?): SpeechSession = FailedSession(SpeechFailure.Network)
                },
                recorderFactory = { burstRecorder },
                scope = scope,
            )

            wsClient.start(
                PairingCredentials(
                    origin = "https://127.0.0.1:${server.port}",
                    hostLabel = "127.0.0.1:${server.port}",
                    deviceId = "device_voice_burst",
                    bearerToken = "device_" + "77".repeat(32),
                    expiresAt = System.currentTimeMillis() + 86_400_000L,
                    spkiPin = tls.spkiPin,
                ),
            )
            withTimeout(5_000L) { onlineSignal.await() }

            // Also enqueue >10 coalesced P3 viewport.ack frames right as the 25-chunk audio burst begins.
            repeat(12) { idx ->
                wsClient.enqueue(
                    stream = JarvisProtocol.STREAM_VIEWPORT,
                    type = "viewport.ack",
                    payload = buildJsonObject { put("frame_id", "vf_pre_$idx") },
                    priority = JarvisProtocol.PRIORITY_P3,
                    coalesceKey = "viewport.ack:vf_pre_$idx",
                )
            }

            val session = bridge.start()
            val collected = mutableListOf<SpeechEvent>()
            val collectJob = launch { session.events.toList(collected) }

            withTimeout(5_000L) {
                allChunksReceived.await()
                session.release()
                collectJob.join()
            }

            assertEquals((0 until 25).toList(), receivedChunkSeqs.toList())
            assertEquals("audio.start", receivedAudioTypes.first())
            assertEquals("audio.stop", receivedAudioTypes.last())
            assertEquals(27, receivedAudioTypes.size)
            assertEquals(SpeechEvent.Final("25 chunks intact"), collected.last())
        } finally {
            wsClient.stop()
            serverSockets.forEach { runCatching { it.close(1000, "test done") } }
            scope.cancel()
            server.shutdown()
        }
    }
}
