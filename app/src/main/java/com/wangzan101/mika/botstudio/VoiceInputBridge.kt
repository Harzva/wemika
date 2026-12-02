package com.wangzan101.mika.botstudio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import com.wangzan101.mika.voice.FailedSession
import com.wangzan101.mika.voice.Pcm16
import com.wangzan101.mika.voice.PcmRecorder
import com.wangzan101.mika.voice.SessionEvents
import com.wangzan101.mika.voice.SpeechEngineSpec
import com.wangzan101.mika.voice.SpeechEvent
import com.wangzan101.mika.voice.SpeechFailure
import com.wangzan101.mika.voice.SpeechSession
import com.wangzan101.mika.voice.StreamingRecorder
import com.wangzan101.mika.voice.SystemSpeech
import com.wangzan101.mika.voice.SystemSpeechSession
import com.wangzan101.mika.voice.VoiceSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * [VoiceSource] bridge for `botStudio`:
 * - When online (`isOnline() == true`), streams 16 kHz mono `pcm_s16le` (`<= 32768 B/chunk`) over `Stream A`
 *   (`audio.start` -> `audio.chunk` -> `audio.stop` / `audio.cancel`) to Desktop ASR with zero cloud ASR keys on phone.
 * - When offline or in isolated local mode, falls back cleanly to Android [SystemSpeechSession] (or injected [offlineFallback]).
 */
class VoiceInputBridge(
    private val isOnline: () -> Boolean,
    private val activeBotId: () -> String?,
    private val sendFrame: (stream: String, type: String, payload: JsonObject, priority: Int) -> Boolean,
    private val hasRecordPermission: () -> Boolean,
    private val offlineFallback: VoiceSource,
    private val recorderFactory: () -> StreamingRecorder = {
        PcmRecorder(maxMs = MAX_DURATION_MS, streaming = true, unbounded = false, chunkMs = 50)
    },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val startTimeoutMs: Long = DEFAULT_START_TIMEOUT_MS,
    private val finalTimeoutMs: Long = DEFAULT_FINAL_TIMEOUT_MS,
) : VoiceSource {
    private sealed interface AudioSignal {
        data object Started : AudioSignal
        data class Stopped(val canceled: Boolean) : AudioSignal
        data class Transcript(val text: String, val isFinal: Boolean) : AudioSignal
        data class Error(val code: String, val message: String) : AudioSignal
    }

    private val activeSessions = ConcurrentHashMap<String, DesktopStreamSession>()

    override fun spec(): SpeechEngineSpec {
        return if (isOnline()) {
            SpeechEngineSpec.System(onDevice = false)
        } else {
            offlineFallback.spec()
        }
    }

    override fun start(language: String?): SpeechSession {
        if (!isOnline()) {
            return offlineFallback.start(language)
        }
        if (!hasRecordPermission()) {
            return FailedSession(SpeechFailure.NoPermission)
        }
        val recorder = recorderFactory()
        if (!recorder.start()) {
            return FailedSession(SpeechFailure.MicUnavailable)
        }
        val audioId = "aud_${UuidV7.generate().replace("-", "").take(12)}"
        val session = DesktopStreamSession(
            audioId = audioId,
            botId = activeBotId(),
            recorder = recorder,
        )
        activeSessions[audioId] = session
        session.begin()
        return session
    }

    fun handleEnvelope(envelope: JarvisEnvelope) {
        if (envelope.stream != JarvisProtocol.STREAM_AUDIO) return
        val audioId = (envelope.payload["audio_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            ?.takeIf { it.isNotBlank() }
        val targetSession = when {
            audioId != null -> activeSessions[audioId]
            activeSessions.size == 1 -> activeSessions.values.firstOrNull()
            else -> null
        } ?: return

        when (envelope.type) {
            "audio.started" -> targetSession.onSignal(AudioSignal.Started)
            "audio.stopped" -> {
                val canceled = (envelope.payload["canceled"] as? kotlinx.serialization.json.JsonPrimitive)
                    ?.content?.toBooleanStrictOrNull() ?: false
                targetSession.onSignal(AudioSignal.Stopped(canceled))
            }
            "audio.transcript" -> {
                val parsed = runCatching {
                    JarvisProtocol.decodePayload<AudioTranscriptPayload>(envelope.payload)
                }.getOrNull() ?: return
                targetSession.onSignal(AudioSignal.Transcript(parsed.text, parsed.is_final))
            }
            "audio.error" -> {
                val parsed = runCatching {
                    JarvisProtocol.decodePayload<AudioErrorPayload>(envelope.payload)
                }.getOrNull() ?: return
                targetSession.onSignal(AudioSignal.Error(parsed.code, parsed.message))
            }
        }
    }

    fun onDisconnected() {
        for (session in activeSessions.values) {
            session.onSignal(AudioSignal.Error("ASR_DISCONNECTED", "Desktop connection lost"))
        }
    }

    private inner class DesktopStreamSession(
        private val audioId: String,
        private val botId: String?,
        private val recorder: StreamingRecorder,
    ) : SpeechSession {
        private val out = SessionEvents()
        override val events: Flow<SpeechEvent> = out.flow
        override val live: Boolean = true

        private val startedSignal = CompletableDeferred<Unit>()
        private val finalTranscript = CompletableDeferred<String>()
        private var workJob: Job? = null
        private var levelJob: Job? = null
        @Volatile private var released = false
        @Volatile private var seqCounter = 0
        @Volatile private var totalBytesSent = 0

        fun begin() {
            levelJob = scope.launch {
                recorder.level.collect { out.send(SpeechEvent.Level(it)) }
            }
            workJob = scope.launch { runStream() }
        }

        fun onSignal(signal: AudioSignal) {
            when (signal) {
                AudioSignal.Started -> startedSignal.complete(Unit)
                is AudioSignal.Stopped -> {
                    if (signal.canceled) {
                        finalTranscript.completeExceptionally(AsrErrorException("ASR_ABORTED", "Canceled"))
                    }
                }
                is AudioSignal.Transcript -> {
                    if (signal.isFinal) {
                        finalTranscript.complete(signal.text)
                    } else if (signal.text.isNotEmpty()) {
                        out.send(SpeechEvent.Partial("", signal.text))
                    }
                }
                is AudioSignal.Error -> {
                    val err = AsrErrorException(signal.code, signal.message)
                    startedSignal.completeExceptionally(err)
                    finalTranscript.completeExceptionally(err)
                }
            }
        }

        private suspend fun runStream() {
            try {
                val startSent = sendFrame(
                    JarvisProtocol.STREAM_AUDIO,
                    "audio.start",
                    JarvisProtocol.encodePayload(
                        AudioStartPayload(
                            audio_id = audioId,
                            bot_id = botId,
                            codec = "pcm_s16le",
                            sample_rate = 16000,
                            channels = 1,
                        ),
                    ),
                    JarvisProtocol.PRIORITY_P3,
                )
                if (!startSent) {
                    out.finish(SpeechEvent.Failed(SpeechFailure.Network))
                    return
                }
                withTimeout(startTimeoutMs) { startedSignal.await() }

                for (samples in recorder.chunks) {
                    if (out.cancelled) break
                    if (samples.isEmpty()) continue
                    val pcmBytes = Pcm16.toBytes(samples)
                    var offset = 0
                    while (offset < pcmBytes.size && !out.cancelled) {
                        val remainingBudget = MAX_TOTAL_BYTES - totalBytesSent
                        if (remainingBudget <= 0) break
                        val len = minOf(MAX_CHUNK_BYTES, pcmBytes.size - offset, remainingBudget)
                        if (len <= 0) break
                        val slice = if (offset == 0 && len == pcmBytes.size) {
                            pcmBytes
                        } else {
                            pcmBytes.copyOfRange(offset, offset + len)
                        }
                        val b64 = Base64.getEncoder().encodeToString(slice)
                        val sent = sendFrame(
                            JarvisProtocol.STREAM_AUDIO,
                            "audio.chunk",
                            JarvisProtocol.encodePayload(
                                AudioChunkPayload(
                                    audio_id = audioId,
                                    seq = seqCounter++,
                                    data_b64 = b64,
                                ),
                            ),
                            JarvisProtocol.PRIORITY_P3,
                        )
                        if (!sent) throw AsrErrorException("ASR_SEND_FAILED", "Disconnected while streaming audio")
                        totalBytesSent += len
                        offset += len
                    }
                }

                if (!out.cancelled) {
                    val stopSent = sendFrame(
                        JarvisProtocol.STREAM_AUDIO,
                        "audio.stop",
                        JarvisProtocol.encodePayload(AudioStopPayload(audio_id = audioId)),
                        JarvisProtocol.PRIORITY_P3,
                    )
                    if (!stopSent) throw AsrErrorException("ASR_SEND_FAILED", "Disconnected before audio.stop")
                    val text = withTimeout(finalTimeoutMs) { finalTranscript.await() }
                    out.finish(SpeechEvent.Final(text.trim()))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AsrErrorException) {
                if (e.code == "ASR_ABORTED") {
                    out.cancel()
                } else {
                    out.finish(SpeechEvent.Failed(mapFailure(e.code)))
                }
            } catch (_: Exception) {
                out.finish(SpeechEvent.Failed(SpeechFailure.Network))
            } finally {
                activeSessions.remove(audioId)
                levelJob?.cancel()
                recorder.cancel()
            }
        }

        private fun mapFailure(code: String): SpeechFailure = when (code) {
            "ASR_BUSY" -> SpeechFailure.Busy
            "ASR_UNAVAILABLE", "ASR_CODEC_UNSUPPORTED" ->
                SpeechFailure.Unavailable(SpeechEngineSpec.Why.SystemFailed)
            else -> SpeechFailure.Network
        }

        @Synchronized
        override fun release() {
            if (released || out.finished || out.cancelled) return
            released = true
            out.send(SpeechEvent.Converting)
            levelJob?.cancel()
            scope.launch { recorder.stop() }
        }

        @Synchronized
        override fun cancel() {
            if (!out.cancel()) return
            activeSessions.remove(audioId)
            workJob?.cancel()
            levelJob?.cancel()
            recorder.cancel()
            sendFrame(
                JarvisProtocol.STREAM_AUDIO,
                "audio.cancel",
                JarvisProtocol.encodePayload(AudioStopPayload(audio_id = audioId, reason = "cancel")),
                JarvisProtocol.PRIORITY_P3,
            )
        }
    }

    private class AsrErrorException(val code: String, message: String) : Exception(message)

    companion object {
        const val MAX_CHUNK_BYTES = 32_768
        const val MAX_TOTAL_BYTES = 959_998
        const val MAX_DURATION_MS = 30_000
        private const val DEFAULT_START_TIMEOUT_MS = 10_000L
        private const val DEFAULT_FINAL_TIMEOUT_MS = 15_000L

        fun systemSpeechFallback(context: Context): VoiceSource = object : VoiceSource {
            private val appContext = context.applicationContext

            override fun spec(): SpeechEngineSpec {
                val cap = SystemSpeech.capability(appContext)
                return when {
                    cap.usable -> SpeechEngineSpec.System(cap.onDevice)
                    cap.available -> SpeechEngineSpec.Unavailable(SpeechEngineSpec.Why.SystemNoResponse)
                    else -> SpeechEngineSpec.Unavailable(SpeechEngineSpec.Why.SystemGone)
                }
            }

            override fun start(language: String?): SpeechSession {
                if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    return FailedSession(SpeechFailure.NoPermission)
                }
                val cap = SystemSpeech.capability(appContext)
                if (!cap.usable) {
                    return FailedSession(
                        SpeechFailure.Unavailable(
                            if (cap.available) SpeechEngineSpec.Why.SystemNoResponse else SpeechEngineSpec.Why.SystemGone,
                        ),
                    )
                }
                val tag = language ?: SystemSpeech.speechTag(com.wangzan101.mika.i18n.AppLanguage.current(appContext))
                val compat = SystemSpeech.serviceCompatibility()
                return SystemSpeechSession(
                    context = appContext,
                    onDevice = cap.onDevice,
                    languageTag = tag,
                    attempts = SystemSpeech.attempts(SystemSpeech.services(appContext), null, compat),
                    compatibility = compat,
                )
            }
        }
    }
}
