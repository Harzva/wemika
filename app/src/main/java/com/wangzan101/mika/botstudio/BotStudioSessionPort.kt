package com.wangzan101.mika.botstudio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.personal.A2uiApprovalRequest
import com.wangzan101.mika.core.personal.ApprovalDecision
import com.wangzan101.mika.core.personal.BotRosterEntry
import com.wangzan101.mika.core.personal.ConnectionState
import com.wangzan101.mika.core.personal.PersonalMessage
import com.wangzan101.mika.core.personal.PersonalSessionPort
import com.wangzan101.mika.core.personal.PersonalSessionState
import com.wangzan101.mika.core.personal.PersonalTask
import com.wangzan101.mika.core.personal.SignedApprovalProof
import com.wangzan101.mika.core.remote.HttpRequest
import com.wangzan101.mika.core.remote.HttpResponse
import com.wangzan101.mika.core.remote.RemoteStatus
import com.wangzan101.mika.core.remote.RemoteTask
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.voice.PcmRecorder
import com.wangzan101.mika.voice.StreamingRecorder
import com.wangzan101.mika.voice.VoiceSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

@Serializable
internal data class SsotProjectionCache(
    val sessionEpoch: Long = 0L,
    val lastSeqId: Long = 0L,
    val hostLabel: String = "",
    val bots: List<BotRosterEntry> = emptyList(),
    val activeBotId: String? = null,
    val messages: List<PersonalMessage> = emptyList(),
    val tasks: List<PersonalTask> = emptyList(),
    val pendingApprovals: List<A2uiApprovalRequest> = emptyList(),
    val unknownOutcomeTaskIds: Set<String> = emptySet(),
)

/**
 * Desktop-Authoritative SSOT [PersonalSessionPort] for `botStudio`.
 *
 * - Online state is hydrated exclusively from Desktop `/v1/jarvis/ws` (`snapshot_resync`, `agui.event`,
 *   `roster.snapshot`, `approval.*`, `turn.unknown_outcome`), persisted to a read-only projection cache
 *   (`files/botstudio/ssot-cache.json`) via [AtomicFiles].
 * - Zero dual-brain merging: `switchMode(true)` physically switches to isolated [local] (`LocalPersonalSessionPort`).
 * - Offline mode keeps at most a single local `draftText` string (NEVER queued, NEVER auto-replayed on reconnect).
 * - Disconnect (>8s heartbeat timeout / close `4000`/`4001` / `turn.unknown_outcome`) marks interrupted live turns
 *   as `unknown_outcome` with zero auto-replay.
 */
class BotStudioSessionPort internal constructor(
    private val local: PersonalSessionPort,
    val pairingStore: PairingStore,
    val wsClient: JarvisWsClient,
    private val signer: A2uiBiometricSigner,
    val viewportCache: DesktopViewportCache,
    private val ssotCacheFile: File,
    reverseMcpHandler: (HttpRequest) -> HttpResponse,
    voiceFallback: VoiceSource,
    hasRecordPermission: () -> Boolean,
    recorderFactory: () -> StreamingRecorder = {
        PcmRecorder(maxMs = VoiceInputBridge.MAX_DURATION_MS, streaming = true, unbounded = false, chunkMs = 50)
    },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clock: () -> Long = System::currentTimeMillis,
    private val onPhoneBotLocalStop: () -> Unit = {},
) : PersonalSessionPort {

    constructor(
        context: Context,
        local: PersonalSessionPort,
        reverseMcpHandler: (HttpRequest) -> HttpResponse,
        biometricDelegate: BiometricPromptDelegate = FailClosedBiometricPromptDelegate,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        onPhoneBotLocalStop: () -> Unit = {},
    ) : this(
        local = local,
        pairingStore = PairingStore(File(context.filesDir, "botstudio")),
        wsClient = JarvisWsClient(
            scope = scope,
            packageName = context.packageName,
            defaultMcpPort = BuildConfig.DEFAULT_MCP_PORT,
        ),
        signer = A2uiBiometricSigner(
            keyBackend = AndroidKeyStoreDeviceKeyBackend(),
            biometricDelegate = biometricDelegate,
        ),
        viewportCache = DesktopViewportCache(),
        ssotCacheFile = File(context.filesDir, "botstudio/ssot-cache.json"),
        reverseMcpHandler = reverseMcpHandler,
        voiceFallback = VoiceInputBridge.systemSpeechFallback(context),
        hasRecordPermission = {
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        },
        scope = scope,
        onPhoneBotLocalStop = onPhoneBotLocalStop,
    )

    private data class InFlightMutation(
        val mutationId: String,
        val botId: String?,
        val ts: Long,
    )

    private val isolatedMode = MutableStateFlow(false)
    private val remoteDraft = MutableStateFlow("")
    private val remoteState = MutableStateFlow(loadInitialRemoteState())
    private val inFlightMutations = ConcurrentHashMap<String, InFlightMutation>()
    private val viewportAckMode = MutableStateFlow(true)

    val pairingConfig: StateFlow<PairingConfig> = pairingStore.config

    internal fun isReverseMcpAllowed(): Boolean =
        !isolatedMode.value && (pairingStore.credentials()?.effectivePhoneBotActive == true)

    val reverseMcpBridge: ReverseMcpBridge = ReverseMcpBridge(
        sendFrame = { stream, type, payload, priority ->
            wsClient.enqueue(stream = stream, type = type, payload = payload, priority = priority)
        },
        endpointHandler = reverseMcpHandler,
        scope = scope,
        isEnabled = ::isReverseMcpAllowed,
    )

    val voiceSource: VoiceInputBridge = VoiceInputBridge(
        isOnline = {
            !isolatedMode.value && wsClient.connectionState.value == ConnectionState.Online
        },
        activeBotId = { remoteState.value.activeBotId },
        sendFrame = { stream, type, payload, priority ->
            wsClient.enqueue(stream = stream, type = type, payload = payload, priority = priority)
        },
        hasRecordPermission = hasRecordPermission,
        offlineFallback = voiceFallback,
        recorderFactory = recorderFactory,
        scope = scope,
    )

    override val state: StateFlow<PersonalSessionState> = combine(
        remoteState,
        local.state,
        isolatedMode,
        remoteDraft,
        wsClient.connectionState,
    ) { remote, localVal, isIsolated, draft, wsConn ->
        if (isIsolated) {
            localVal.copy(isLocalIsolatedMode = true)
        } else {
            val hostLabel = remote.hostLabel.ifBlank { pairingStore.config.value.hostLabel }
            val wsEpoch = wsClient.sessionEpoch.value
            val wsSeq = wsClient.lastSeqId.value
            val resolvedEpoch = maxOf(remote.sessionEpoch, wsEpoch)
            val resolvedSeq = when {
                wsEpoch > remote.sessionEpoch -> wsSeq
                remote.sessionEpoch > wsEpoch -> remote.lastSeqId
                else -> maxOf(remote.lastSeqId, wsSeq)
            }
            remote.copy(
                connectionState = wsConn,
                hostLabel = hostLabel,
                draftText = draft,
                isLocalIsolatedMode = false,
                sessionEpoch = resolvedEpoch,
                lastSeqId = resolvedSeq,
            )
        }
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = remoteState.value,
    )

    private val wsListener = object : JarvisWsClient.Listener {
        override fun onHelloAck(ack: HelloAckPayload) {
            if (ack.session_epoch > 0L) {
                pairingStore.updateSessionEpoch(ack.session_epoch, ack.primary_bot_id)
            }
            val ackRole = PairingRole.fromWire(ack.role)
            val updatedCreds = pairingStore.updateDesktopPhoneBotState(
                role = ackRole,
                desktopAllowed = ack.desktop_phonebot_allowed,
            )
            updatedCreds?.let(wsClient::updateCredentials)
            if (!ack.desktop_phonebot_allowed || ackRole == PairingRole.Client) {
                reverseMcpBridge.cancelAll()
                onPhoneBotLocalStop()
            }
            remoteState.update { cur ->
                val resolvedActive = if (ackRole == PairingRole.PhoneBot) {
                    null
                } else {
                    cur.activeBotId ?: ack.primary_bot_id
                }
                val epochChanged = ack.session_epoch > 0L && ack.session_epoch != cur.sessionEpoch
                cur.copy(
                    sessionEpoch = if (ack.session_epoch > 0L) ack.session_epoch else cur.sessionEpoch,
                    lastSeqId = if (epochChanged) 0L else cur.lastSeqId,
                    activeBotId = resolvedActive,
                    activeBotTarget = resolvedActive,
                    hostLabel = pairingStore.config.value.hostLabel.ifBlank { cur.hostLabel },
                    errorMessage = null,
                    errorSystemType = null,
                )
            }
        }

        override fun onSnapshotResync(snapshot: SnapshotResyncPayload) {
            inFlightMutations.clear()
            val mappedBots = snapshot.bots.map(::mapBot)
            val mappedMessages = flattenMessages(snapshot.messages)
            val mappedTasks = snapshot.active_tasks.map(::mapTask)
            val mappedApprovals = snapshot.pending_approvals.map(::mapApproval)
            val unknownIds = mappedTasks.filter { it.status == STATUS_UNKNOWN_OUTCOME }.map { it.id }.toSet()
            val prevActive = remoteState.value.activeBotId
            val activeBot = when {
                prevActive != null && mappedBots.any { it.id == prevActive } -> prevActive
                snapshot.primary_bot_id != null -> snapshot.primary_bot_id
                else -> mappedBots.firstOrNull { it.isPrimary }?.id ?: mappedBots.firstOrNull()?.id
            }
            val next = remoteState.value.copy(
                messages = mappedMessages,
                tasks = mappedTasks,
                bots = mappedBots,
                activeBotId = activeBot,
                activeBotTarget = activeBot,
                pendingApprovals = mappedApprovals,
                isBusy = mappedTasks.any { !it.terminal && it.status != STATUS_UNKNOWN_OUTCOME },
                sessionEpoch = snapshot.session_epoch,
                lastSeqId = snapshot.seq_id,
                isUnknownOutcome = unknownIds.isNotEmpty(),
                unknownOutcomeTaskIds = unknownIds,
                errorMessage = null,
                errorSystemType = null,
            )
            persistProjectionCache(next)
            remoteState.value = next
        }

        override fun onEnvelope(envelope: JarvisEnvelope) {
            when (envelope.stream) {
                JarvisProtocol.STREAM_REVERSE_MCP -> reverseMcpBridge.handleEnvelope(envelope)
                JarvisProtocol.STREAM_AUDIO -> voiceSource.handleEnvelope(envelope)
                JarvisProtocol.STREAM_VIEWPORT -> handleViewportEnvelope(envelope)
                JarvisProtocol.STREAM_A2UI -> handleA2uiEnvelope(envelope)
                JarvisProtocol.STREAM_AGUI -> handleAguiEnvelope(envelope)
                JarvisProtocol.STREAM_CONTROL -> handleControlEnvelope(envelope)
            }
        }

        override fun onDisconnected(reason: DisconnectReason, detail: String?) {
            voiceSource.onDisconnected()
            reverseMcpBridge.cancelAll()

            val pendingMutations = inFlightMutations.keys().toList()
            inFlightMutations.clear()

            remoteState.update { cur ->
                val activeLiveTaskIds = cur.tasks
                    .filter { !it.terminal && it.status != STATUS_UNKNOWN_OUTCOME }
                    .map { it.id }
                    .toSet()
                val affectedIds = activeLiveTaskIds + pendingMutations
                if (affectedIds.isEmpty() && reason != DisconnectReason.AuthorityLost) {
                    return@update cur.copy(
                        isBusy = false,
                        errorMessage = if (reason == DisconnectReason.HeartbeatTimeout) {
                            "Desktop heartbeat missed (>8s). Connection paused."
                        } else {
                            cur.errorMessage
                        },
                        errorSystemType = if (reason == DisconnectReason.HeartbeatTimeout) "heartbeat_timeout" else cur.errorSystemType,
                    )
                }

                val updatedTasks = cur.tasks.map { task ->
                    if (task.id in activeLiveTaskIds) {
                        task.copy(
                            status = STATUS_UNKNOWN_OUTCOME,
                            detail = "Connection lost; outcome unknown (will not auto-replay).",
                            detailSystemType = STATUS_UNKNOWN_OUTCOME,
                        )
                    } else {
                        task
                    }
                }
                val newUnknownIds = cur.unknownOutcomeTaskIds + affectedIds
                val msgText = when (reason) {
                    DisconnectReason.AuthorityLost -> "Device authorization revoked or expired. Re-pair on Desktop."
                    DisconnectReason.HeartbeatTimeout -> "Desktop heartbeat timed out (>8s). In-flight outcome is unknown and will not auto-replay."
                    else -> "Connection interrupted. In-flight outcome is unknown and will not auto-replay."
                }
                val nextMessages = if (affectedIds.isNotEmpty()) {
                    cur.messages + PersonalMessage(
                        id = UuidV7.generate(clock()),
                        role = "assistant",
                        text = msgText,
                        at = clock(),
                        error = true,
                        systemType = STATUS_UNKNOWN_OUTCOME,
                    )
                } else {
                    cur.messages
                }
                cur.copy(
                    tasks = updatedTasks,
                    messages = nextMessages,
                    isBusy = false,
                    isUnknownOutcome = affectedIds.isNotEmpty() || cur.isUnknownOutcome,
                    unknownOutcomeTaskIds = newUnknownIds,
                    errorMessage = msgText,
                    errorSystemType = if (reason == DisconnectReason.AuthorityLost) "authority_lost" else STATUS_UNKNOWN_OUTCOME,
                ).also(::persistProjectionCache)
            }
        }
    }

    init {
        wsClient.setReverseMcpStateProvider { fallbackCreds ->
            val latest = pairingStore.credentials() ?: fallbackCreds
            !isolatedMode.value && latest.role != PairingRole.Client && latest.phoneBotEnabled
        }
        wsClient.addListener(wsListener)
    }

    fun connectIfPaired() {
        val creds = pairingStore.credentials() ?: return
        if (!isolatedMode.value) {
            wsClient.start(creds)
        }
    }

    suspend fun pair(
        rawLinkOrUrl: String,
        deviceName: String = "Android",
        manualToken: String? = null,
        manualSpkiPin: String? = null,
        manualCaSpkiPin: String? = null,
        selectedRole: PairingRole? = null,
        enablePhoneBot: Boolean? = null,
    ): PairingCredentials {
        guardNoReverseMcpReentrancy()
        val creds = pairingStore.pair(
            rawLinkOrUrl = rawLinkOrUrl,
            deviceName = deviceName,
            manualToken = manualToken,
            manualSpkiPin = manualSpkiPin,
            manualCaSpkiPin = manualCaSpkiPin,
            selectedRole = selectedRole,
            enablePhoneBot = enablePhoneBot,
        )
        if (!creds.effectivePhoneBotActive) {
            reverseMcpBridge.cancelAll()
            onPhoneBotLocalStop()
        }
        wsClient.resetCursor()
        remoteState.update {
            it.copy(
                hostLabel = creds.hostLabel,
                activeBotId = if (creds.role == PairingRole.PhoneBot) null else (creds.primaryBotId ?: it.activeBotId),
                activeBotTarget = if (creds.role == PairingRole.PhoneBot) null else (creds.primaryBotId ?: it.activeBotTarget),
                errorMessage = null,
                errorSystemType = null,
            )
        }
        if (!isolatedMode.value) {
            wsClient.start(creds)
        }
        return creds
    }

    fun setPhoneBotEnabled(enabled: Boolean): Boolean {
        guardNoReverseMcpReentrancySync()
        val current = pairingStore.credentials() ?: return false
        if (current.role == PairingRole.Client) return false
        val updated = pairingStore.updatePhoneBotEnabled(enabled) ?: return false
        wsClient.updateCredentials(updated)
        if (!enabled) {
            reverseMcpBridge.cancelAll()
            onPhoneBotLocalStop()
        }
        if (!isolatedMode.value && wsClient.connectionState.value == ConnectionState.Online) {
            wsClient.sendRoleUpdate(enabled)
        }
        return true
    }

    fun unpair() {
        guardNoReverseMcpReentrancySync()
        reverseMcpBridge.cancelAll()
        onPhoneBotLocalStop()
        wsClient.stop(resetCursor = true)
        inFlightMutations.clear()
        viewportCache.clear()
        pairingStore.clear()
        if (ssotCacheFile.exists()) ssotCacheFile.delete()
        remoteDraft.value = ""
        remoteState.value = PersonalSessionState(isLocalIsolatedMode = isolatedMode.value)
    }

    fun selectBot(botId: String?) {
        guardNoReverseMcpReentrancySync()
        remoteState.update { cur ->
            cur.copy(activeBotId = botId, activeBotTarget = botId)
        }
    }

    fun subscribeViewport(botId: String? = null, target: String = "desktop", ackMode: Boolean = true): Boolean {
        viewportAckMode.value = ackMode
        return wsClient.enqueue(
            stream = JarvisProtocol.STREAM_VIEWPORT,
            type = "viewport.subscribe",
            payload = JarvisProtocol.encodePayload(
                ViewportSubscribePayload(
                    bot_id = botId,
                    target = target,
                    ack_mode = ackMode,
                ),
            ),
            priority = JarvisProtocol.PRIORITY_P2,
        )
    }

    fun unsubscribeViewport(): Boolean = wsClient.enqueue(
        stream = JarvisProtocol.STREAM_VIEWPORT,
        type = "viewport.unsubscribe",
        payload = JsonObject(emptyMap()),
        priority = JarvisProtocol.PRIORITY_P2,
    )

    fun networkChanged() {
        if (!isolatedMode.value) {
            wsClient.networkChanged()
        }
    }

    override suspend fun sendMessage(text: String, targetBotId: String?) {
        guardNoReverseMcpReentrancy()
        if (isolatedMode.value) {
            local.sendMessage(text, targetBotId)
            return
        }
        val clean = text.trim()
        if (clean.isEmpty()) return

        if (pairingConfig.value.role == PairingRole.PhoneBot) {
            remoteState.update {
                it.copy(
                    errorMessage = "PhoneBot-only mode is active; Desktop Bot chat is disabled.",
                    errorSystemType = "phonebot_only",
                )
            }
            return
        }

        if (wsClient.connectionState.value != ConnectionState.Online) {
            // Offline mode keeps a single local draft string; NEVER queue or auto-replay on reconnect.
            remoteDraft.value = clean
            remoteState.update {
                it.copy(
                    errorMessage = "Desktop is offline. Draft kept locally and will not auto-send on reconnect.",
                    errorSystemType = "offline_draft",
                )
            }
            return
        }

        val mutationId = UuidV7.generate(clock())
        val effectiveTarget = targetBotId ?: if (clean.startsWith("@")) null else remoteState.value.activeBotId
        inFlightMutations[mutationId] = InFlightMutation(mutationId, effectiveTarget, clock())

        val sent = wsClient.enqueue(
            stream = JarvisProtocol.STREAM_AGUI,
            type = "chat.send",
            payload = JarvisProtocol.encodePayload(
                ChatSendPayload(
                    target_bot_id = effectiveTarget,
                    text = clean,
                ),
            ),
            priority = JarvisProtocol.PRIORITY_P2,
            clientMutationId = mutationId,
        )
        if (!sent) {
            inFlightMutations.remove(mutationId)
            remoteDraft.value = clean
            remoteState.update {
                it.copy(
                    errorMessage = "Desktop connection unavailable. Draft kept locally.",
                    errorSystemType = "offline_draft",
                )
            }
            return
        }

        remoteDraft.value = ""
        remoteState.update { cur ->
            val userMsg = PersonalMessage(
                id = mutationId,
                role = "user",
                text = clean,
                at = clock(),
                handled = true,
            )
            cur.copy(
                messages = cur.messages + userMsg,
                isBusy = true,
                errorMessage = null,
                errorSystemType = null,
            )
        }
    }

    override fun updateDraft(text: String) {
        if (isolatedMode.value) {
            local.updateDraft(text)
        } else {
            remoteDraft.value = text
        }
    }

    override suspend fun resolveApproval(
        approvalId: String,
        decision: ApprovalDecision,
        signedPayload: SignedApprovalProof?,
    ) {
        guardNoReverseMcpReentrancy()
        if (isolatedMode.value) {
            local.resolveApproval(approvalId, decision, signedPayload)
            return
        }
        val request = remoteState.value.pendingApprovals.firstOrNull { it.approvalId == approvalId }
        if (request == null) {
            remoteState.update {
                it.copy(
                    errorMessage = "Approval request is no longer pending.",
                    errorSystemType = "APPROVAL_NOT_PENDING",
                )
            }
            return
        }

        val creds = pairingStore.credentials()
        if (creds == null) {
            remoteState.update {
                it.copy(
                    errorMessage = "Device is not paired.",
                    errorSystemType = "APPROVAL_KEY_UNBOUND",
                )
            }
            return
        }

        val proof = if (signedPayload != null) {
            signedPayload
        } else {
            when (val res = signer.sign(request, decision, creds.deviceId)) {
                is A2uiBiometricSigner.SignResult.Signed -> res.proof
                is A2uiBiometricSigner.SignResult.Rejected -> {
                    remoteState.update {
                        it.copy(errorMessage = res.message, errorSystemType = res.code)
                    }
                    return
                }
            }
        }

        val decisionStr = if (decision == ApprovalDecision.Approve) "approve" else "deny"
        val mutationId = UuidV7.normalize(proof.clientMutationId) ?: UuidV7.generate(clock())
        val payload = ApprovalResolvePayload(
            approval_id = request.approvalId,
            decision = decisionStr,
            signature_b64 = proof.signatureB64,
            device_id = proof.deviceId,
            action_digest_sha256 = request.actionDigestSha256,
            workspace_real_path = request.workspaceRealPath,
            expires_at = request.expiresAt,
        )
        val enqueued = wsClient.enqueue(
            stream = JarvisProtocol.STREAM_A2UI,
            type = "approval.resolve",
            payload = JarvisProtocol.encodePayload(payload),
            priority = JarvisProtocol.PRIORITY_P1,
            clientMutationId = mutationId,
        )
        if (!enqueued) {
            remoteState.update {
                it.copy(
                    errorMessage = "Cannot send approval while disconnected.",
                    errorSystemType = "APPROVAL_OFFLINE",
                )
            }
        }
    }

    override suspend fun emergencyStop(taskId: String?) {
        guardNoReverseMcpReentrancy()
        if (isolatedMode.value) {
            local.emergencyStop(taskId)
            return
        }
        if (pairingConfig.value.role != PairingRole.Client) {
            reverseMcpBridge.cancelAll()
            onPhoneBotLocalStop()
        }
        val mutationId = UuidV7.generate(clock())
        val resolvedBotId = if (taskId == null) {
            null
        } else {
            remoteState.value.tasks
                .firstOrNull { it.id == taskId }
                ?.conversationId
                ?.takeIf { it.isNotBlank() }
        }
        val payload = EstopPayload(
            bot_id = resolvedBotId,
            task_id = taskId,
        )
        wsClient.enqueue(
            stream = JarvisProtocol.STREAM_CONTROL,
            type = "control.estop",
            payload = JarvisProtocol.encodePayload(payload),
            priority = JarvisProtocol.PRIORITY_P0,
            clientMutationId = mutationId,
        )
    }

    override suspend fun switchMode(isolatedLocal: Boolean) {
        guardNoReverseMcpReentrancy()
        if (isolatedMode.value == isolatedLocal) return
        isolatedMode.value = isolatedLocal
        if (isolatedLocal) {
            reverseMcpBridge.cancelAll()
            onPhoneBotLocalStop()
            wsClient.stop(resetCursor = false)
        } else {
            connectIfPaired()
        }
    }

    override fun refresh() {
        if (isolatedMode.value) {
            local.refresh()
            return
        }
        val creds = pairingStore.credentials()
        if (creds != null && wsClient.connectionState.value == ConnectionState.Offline) {
            wsClient.start(creds)
        } else if (wsClient.connectionState.value == ConnectionState.Online) {
            // Re-request fresh hello/snapshot via JarvisWsClient so reverse_mcp & e2ee metadata stay intact.
            wsClient.sendHello()
        }
    }

    fun notifyReverseMcpTaskEnded(task: RemoteTask, end: TaskState.Terminal): Boolean {
        if (task.owner != ReverseMcpBridge.REVERSE_MCP_OWNER) return false
        val succeeded = end as? TaskState.Succeeded
        val failed = end as? TaskState.Failed
        return reverseMcpBridge.emitCallback(
            ReverseMcpCallbackPayload(
                task_id = task.id,
                status = RemoteStatus.of(end),
                conversation = task.conversation.takeIf { it.isNotBlank() },
                goal = task.goal.takeIf { it.isNotBlank() },
                answer = succeeded?.answer,
                reason = failed?.reason,
                verified = succeeded?.let { if (it.reviewed) it.verified else null },
            ),
        )
    }

    override fun clearError() {
        if (isolatedMode.value) {
            local.clearError()
        } else {
            remoteState.update { it.copy(errorMessage = null, errorSystemType = null) }
        }
    }

    private fun handleControlEnvelope(envelope: JarvisEnvelope) {
        when (envelope.type) {
            "control.estop_ack" -> {
                val ack = runCatching {
                    JarvisProtocol.decodePayload<EstopAckPayload>(envelope.payload)
                }.getOrNull() ?: return
                val stoppedSet = ack.stopped_task_ids.toSet()
                val deniedSet = ack.denied_approval_ids.toSet()
                remoteState.update { cur ->
                    val nextTasks = cur.tasks.map { t ->
                        if (t.id in stoppedSet) t.copy(status = "cancelled") else t
                    }
                    val nextApprovals = cur.pendingApprovals.filterNot { it.approvalId in deniedSet }
                    cur.copy(
                        tasks = nextTasks,
                        pendingApprovals = nextApprovals,
                        isBusy = nextTasks.any { !it.terminal && it.status != STATUS_UNKNOWN_OUTCOME },
                    ).also(::persistProjectionCache)
                }
            }
            "control.task_cancel_ack" -> {
                val ack = runCatching {
                    JarvisProtocol.decodePayload<TaskCancelAckPayload>(envelope.payload)
                }.getOrNull() ?: return
                val mutationId = ack.client_mutation_id ?: envelope.client_mutation_id
                mutationId?.let { inFlightMutations.remove(it) }
                val targetId = ack.task_id?.takeIf { it.isNotBlank() }
                val normalized = normalizeDesktopStatus(ack.status)
                val isUnknown = !ack.ok || normalized == STATUS_UNKNOWN_OUTCOME
                val nextStatus = if (isUnknown) STATUS_UNKNOWN_OUTCOME else normalized
                remoteState.update { cur ->
                    val nextTasks = if (targetId != null) {
                        val hasExisting = cur.tasks.any { it.id == targetId }
                        if (hasExisting) {
                            cur.tasks.map { t ->
                                if (t.id == targetId) {
                                    t.copy(
                                        status = nextStatus,
                                        detail = if (isUnknown) (ack.message ?: "Cancellation unconfirmed; outcome unknown.") else t.detail,
                                        detailSystemType = if (isUnknown) STATUS_UNKNOWN_OUTCOME else t.detailSystemType,
                                    )
                                } else {
                                    t
                                }
                            }
                        } else if (isUnknown) {
                            cur.tasks + PersonalTask(
                                id = targetId,
                                conversationId = ack.bot_id.orEmpty(),
                                title = ack.reason_code ?: "Cancel Outcome Unknown",
                                goal = "",
                                sourceId = mutationId.orEmpty(),
                                at = envelope.ts,
                                status = STATUS_UNKNOWN_OUTCOME,
                                detail = ack.message ?: "Cancellation unconfirmed; outcome unknown.",
                                detailSystemType = STATUS_UNKNOWN_OUTCOME,
                            )
                        } else {
                            cur.tasks
                        }
                    } else {
                        cur.tasks
                    }
                    val nextUnknownIds = when {
                        targetId == null -> cur.unknownOutcomeTaskIds
                        isUnknown -> cur.unknownOutcomeTaskIds + targetId
                        else -> cur.unknownOutcomeTaskIds - targetId
                    }
                    cur.copy(
                        tasks = nextTasks,
                        isBusy = nextTasks.any { !it.terminal && it.status != STATUS_UNKNOWN_OUTCOME },
                        isUnknownOutcome = nextUnknownIds.isNotEmpty() || (isUnknown && cur.isUnknownOutcome) || (isUnknown && targetId == null),
                        unknownOutcomeTaskIds = nextUnknownIds,
                        errorMessage = if (isUnknown) (ack.message ?: "Cancellation unconfirmed; outcome unknown.") else cur.errorMessage,
                        errorSystemType = if (isUnknown) STATUS_UNKNOWN_OUTCOME else cur.errorSystemType,
                    ).also(::persistProjectionCache)
                }
            }
            "control.role_state" -> {
                val state = runCatching {
                    JarvisProtocol.decodePayload<ControlRoleStatePayload>(envelope.payload)
                }.getOrNull() ?: return
                val nextRole = PairingRole.fromWire(state.role)
                val updatedCreds = pairingStore.updateDesktopPhoneBotState(
                    role = nextRole,
                    desktopAllowed = state.desktop_phonebot_allowed,
                )
                updatedCreds?.let(wsClient::updateCredentials)
                if (!state.desktop_phonebot_allowed || !state.phonebot_enabled || nextRole == PairingRole.Client) {
                    reverseMcpBridge.cancelAll()
                    onPhoneBotLocalStop()
                }
            }
            "control.error" -> {
                val err = runCatching {
                    JarvisProtocol.decodePayload<ControlErrorPayload>(envelope.payload)
                }.getOrNull() ?: return
                val mutationId = envelope.client_mutation_id
                val hadInFlight = mutationId != null && inFlightMutations.remove(mutationId) != null
                val isValidation = err.code in VALIDATION_ERROR_CODES
                remoteState.update { cur ->
                    val markUnknown = hadInFlight && !isValidation
                    val unknownSet = if (markUnknown) {
                        cur.unknownOutcomeTaskIds + checkNotNull(mutationId)
                    } else {
                        cur.unknownOutcomeTaskIds
                    }
                    val nextMessages = if (hadInFlight && isValidation) {
                        cur.messages.filterNot { it.id == mutationId }
                    } else {
                        cur.messages
                    }
                    cur.copy(
                        messages = nextMessages,
                        isBusy = if (hadInFlight) cur.tasks.any { !it.terminal && it.status != STATUS_UNKNOWN_OUTCOME } else cur.isBusy,
                        isUnknownOutcome = cur.isUnknownOutcome || markUnknown,
                        unknownOutcomeTaskIds = unknownSet,
                        errorMessage = err.message.ifBlank { err.code },
                        errorSystemType = if (markUnknown) STATUS_UNKNOWN_OUTCOME else err.code.ifBlank { "control_error" },
                    )
                }
            }
        }
    }

    private fun handleA2uiEnvelope(envelope: JarvisEnvelope) {
        when (envelope.type) {
            "approval.request" -> {
                val dto = runCatching {
                    JarvisProtocol.decodePayload<ApprovalRequestDto>(envelope.payload)
                }.getOrNull() ?: return
                val mapped = mapApproval(dto)
                remoteState.update { cur ->
                    val updated = cur.pendingApprovals.filterNot { it.approvalId == mapped.approvalId } + mapped
                    cur.copy(pendingApprovals = updated).also(::persistProjectionCache)
                }
            }
            "approval.resolved" -> {
                val res = runCatching {
                    JarvisProtocol.decodePayload<ApprovalResolvedPayload>(envelope.payload)
                }.getOrNull() ?: return
                remoteState.update { cur ->
                    val updated = cur.pendingApprovals.filterNot { it.approvalId == res.approval_id }
                    cur.copy(pendingApprovals = updated).also(::persistProjectionCache)
                }
            }
        }
    }

    private fun handleAguiEnvelope(envelope: JarvisEnvelope) {
        when (envelope.type) {
            "roster.snapshot" -> {
                val roster = runCatching {
                    JarvisProtocol.decodePayload<RosterSnapshotPayload>(envelope.payload)
                }.getOrNull() ?: return
                val mappedBots = roster.bots.map(::mapBot)
                remoteState.update { cur ->
                    val active = when {
                        cur.activeBotId != null && mappedBots.any { it.id == cur.activeBotId } -> cur.activeBotId
                        roster.primary_bot_id != null -> roster.primary_bot_id
                        else -> mappedBots.firstOrNull { it.isPrimary }?.id ?: mappedBots.firstOrNull()?.id
                    }
                    cur.copy(
                        bots = mappedBots,
                        activeBotId = active,
                        activeBotTarget = active,
                    ).also(::persistProjectionCache)
                }
            }
            "turn.unknown_outcome" -> {
                val uo = runCatching {
                    JarvisProtocol.decodePayload<UnknownOutcomePayload>(envelope.payload)
                }.getOrNull() ?: return
                uo.client_mutation_id?.let { inFlightMutations.remove(it) }
                val targetId = uo.task_id ?: uo.stream_id ?: uo.client_mutation_id
                remoteState.update { cur ->
                    val nextTasks = if (targetId != null) {
                        val existing = cur.tasks.any { it.id == targetId }
                        if (existing) {
                            cur.tasks.map { t ->
                                if (t.id == targetId) {
                                    t.copy(
                                        status = STATUS_UNKNOWN_OUTCOME,
                                        detail = uo.message ?: "Outcome unknown",
                                        detailSystemType = STATUS_UNKNOWN_OUTCOME,
                                    )
                                } else {
                                    t
                                }
                            }
                        } else {
                            cur.tasks + PersonalTask(
                                id = targetId,
                                conversationId = uo.bot_id.orEmpty(),
                                title = uo.reason_code ?: "Unknown Outcome",
                                goal = "",
                                sourceId = uo.client_mutation_id.orEmpty(),
                                at = envelope.ts,
                                status = STATUS_UNKNOWN_OUTCOME,
                                detail = uo.message ?: "Outcome unknown",
                                detailSystemType = STATUS_UNKNOWN_OUTCOME,
                            )
                        }
                    } else {
                        cur.tasks
                    }
                    val newUnknownSet = if (targetId != null) cur.unknownOutcomeTaskIds + targetId else cur.unknownOutcomeTaskIds
                    val msg = PersonalMessage(
                        id = UuidV7.generate(clock()),
                        role = "assistant",
                        text = uo.message ?: "Task outcome is unknown and will not auto-replay.",
                        at = envelope.ts,
                        taskId = targetId,
                        error = true,
                        systemType = STATUS_UNKNOWN_OUTCOME,
                    )
                    cur.copy(
                        tasks = nextTasks,
                        messages = cur.messages + msg,
                        isBusy = nextTasks.any { !it.terminal && it.status != STATUS_UNKNOWN_OUTCOME },
                        isUnknownOutcome = true,
                        unknownOutcomeTaskIds = newUnknownSet,
                        errorMessage = msg.text,
                        errorSystemType = STATUS_UNKNOWN_OUTCOME,
                    ).also(::persistProjectionCache)
                }
            }
            "agui.event" -> handleAguiEventPayload(envelope)
        }
    }

    private fun handleAguiEventPayload(envelope: JarvisEnvelope) {
        val kind = (envelope.payload["kind"] as? JsonPrimitive)?.contentOrNull ?: return
        when (kind) {
            "task.accepted", "task.updated", "task.completed", "task.failed", "task.canceled", "steering.updated" -> {
                val dto = runCatching {
                    JarvisProtocol.decodePayload<DesktopTaskDto>(envelope.payload)
                }.getOrNull() ?: return
                dto.client_mutation_id?.let { inFlightMutations.remove(it) }
                val mapped = mapTask(dto)
                remoteState.update { cur ->
                    val replaced = if (cur.tasks.any { it.id == mapped.id }) {
                        cur.tasks.map { if (it.id == mapped.id) mapped else it }
                    } else {
                        cur.tasks + mapped
                    }
                    val unknownSet = if (mapped.status == STATUS_UNKNOWN_OUTCOME) {
                        cur.unknownOutcomeTaskIds + mapped.id
                    } else {
                        cur.unknownOutcomeTaskIds - mapped.id
                    }
                    cur.copy(
                        tasks = replaced,
                        isBusy = replaced.any { !it.terminal && it.status != STATUS_UNKNOWN_OUTCOME },
                        isUnknownOutcome = unknownSet.isNotEmpty(),
                        unknownOutcomeTaskIds = unknownSet,
                    ).also(::persistProjectionCache)
                }
            }
            "agui.projected", "agui.run_finished" -> {
                val streamId = (envelope.payload["stream_id"] as? JsonPrimitive)?.contentOrNull
                val eventObj = envelope.payload["event"] as? JsonObject ?: return
                val eventType = (eventObj["type"] as? JsonPrimitive)?.contentOrNull ?: return
                when (eventType) {
                    "TEXT_MESSAGE_START" -> {
                        val msgId = (eventObj["messageId"] as? JsonPrimitive)?.contentOrNull ?: streamId ?: UuidV7.generate(clock())
                        remoteState.update { cur ->
                            if (cur.messages.any { it.id == msgId }) return@update cur
                            val msg = PersonalMessage(
                                id = msgId,
                                role = "assistant",
                                text = "",
                                at = envelope.ts,
                                taskId = streamId,
                                handled = false,
                            )
                            cur.copy(messages = cur.messages + msg, isBusy = true)
                        }
                    }
                    "TEXT_MESSAGE_CONTENT" -> {
                        val msgId = (eventObj["messageId"] as? JsonPrimitive)?.contentOrNull ?: streamId ?: return
                        val delta = (eventObj["delta"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                        if (delta.isEmpty()) return
                        remoteState.update { cur ->
                            val found = cur.messages.any { it.id == msgId }
                            val updated = if (found) {
                                cur.messages.map { m ->
                                    if (m.id == msgId) m.copy(text = m.text + delta) else m
                                }
                            } else {
                                cur.messages + PersonalMessage(
                                    id = msgId,
                                    role = "assistant",
                                    text = delta,
                                    at = envelope.ts,
                                    taskId = streamId,
                                    handled = false,
                                )
                            }
                            cur.copy(messages = updated)
                        }
                    }
                    "TEXT_MESSAGE_END" -> {
                        val msgId = (eventObj["messageId"] as? JsonPrimitive)?.contentOrNull ?: streamId ?: return
                        remoteState.update { cur ->
                            val updated = cur.messages.map { m ->
                                if (m.id == msgId) m.copy(handled = true) else m
                            }
                            cur.copy(messages = updated).also(::persistProjectionCache)
                        }
                    }
                    "RUN_STARTED" -> remoteState.update { it.copy(isBusy = true) }
                    "RUN_FINISHED" -> remoteState.update { cur ->
                        cur.copy(isBusy = false).also(::persistProjectionCache)
                    }
                    "RUN_ERROR" -> {
                        val code = (eventObj["code"] as? JsonPrimitive)?.contentOrNull
                        val message = (eventObj["message"] as? JsonPrimitive)?.contentOrNull ?: "Run failed"
                        val isUnknown = code == "TERMINAL_STATUS_UNKNOWN" || code == "RUN_OUTCOME_UNKNOWN"
                        remoteState.update { cur ->
                            val nextUnknown = if (isUnknown && streamId != null) cur.unknownOutcomeTaskIds + streamId else cur.unknownOutcomeTaskIds
                            cur.copy(
                                isBusy = false,
                                isUnknownOutcome = cur.isUnknownOutcome || isUnknown,
                                unknownOutcomeTaskIds = nextUnknown,
                                errorMessage = message,
                                errorSystemType = if (isUnknown) STATUS_UNKNOWN_OUTCOME else code,
                            ).also(::persistProjectionCache)
                        }
                    }
                }
            }
        }
    }

    private fun handleViewportEnvelope(envelope: JarvisEnvelope) {
        if (envelope.type != "viewport.frame") return
        val frame = runCatching {
            JarvisProtocol.decodePayload<ViewportFramePayload>(envelope.payload)
        }.getOrNull() ?: return
        if (frame.frame_id.isBlank() || frame.jpeg_b64.isBlank()) return
        val bytes = runCatching { Base64.getDecoder().decode(frame.jpeg_b64) }.getOrNull() ?: return
        val stored = viewportCache.put(
            frameId = frame.frame_id,
            jpegBytes = bytes,
            botId = frame.bot_id,
            hostId = frame.host_id,
            target = frame.target,
            width = frame.width,
            height = frame.height,
            ts = frame.ts,
        )
        if (!stored) return
        remoteState.update { it.copy(desktopFrame = bytes) }
        if (viewportAckMode.value) {
            wsClient.enqueue(
                stream = JarvisProtocol.STREAM_VIEWPORT,
                type = "viewport.ack",
                payload = JarvisProtocol.encodePayload(ViewportAckPayload(frame_id = frame.frame_id)),
                priority = JarvisProtocol.PRIORITY_P3,
                coalesceKey = "viewport.ack:${frame.frame_id}",
            )
        }
    }

    private fun mapBot(dto: RosterBotDto): BotRosterEntry = BotRosterEntry(
        id = dto.id,
        name = dto.name.ifBlank { dto.title ?: dto.id },
        hostId = dto.hostId,
        hostLabel = dto.hostLabel,
        kind = dto.executorKind.ifBlank { dto.executionLocation.orEmpty() },
        status = if (dto.online) "online" else (dto.statusReason ?: "offline"),
        isPrimary = dto.isPrimary,
        isRemoteNode = dto.executionLocation == "node" || dto.executorKind == "remote",
        capabilities = listOfNotNull(dto.harness?.takeIf { it.isNotBlank() }),
    )

    private fun flattenMessages(byBot: Map<String, List<DesktopMessageDto>>): List<PersonalMessage> =
        byBot.entries.flatMap { (botId, list) ->
            list.map { m ->
                PersonalMessage(
                    id = m.id.ifBlank { "$botId:${m.ts}" },
                    role = if (m.role == "bot") "assistant" else m.role,
                    text = m.text,
                    at = m.ts,
                    taskId = m.taskId ?: m.runId,
                    handled = true,
                )
            }
        }.sortedBy { it.at }

    private fun mapTask(dto: DesktopTaskDto): PersonalTask = PersonalTask(
        id = dto.task_id.ifBlank { dto.stream_id },
        conversationId = dto.bot_id,
        title = dto.bot_id.ifBlank { "Task" },
        goal = "",
        sourceId = dto.client_mutation_id.orEmpty(),
        at = dto.created_at,
        status = normalizeDesktopStatus(dto.status, dto.raw_status),
        detail = dto.reason_code.orEmpty(),
        delivered = true,
        detailSystemType = if (dto.replay_forbidden) STATUS_UNKNOWN_OUTCOME else null,
    )

    private fun mapApproval(dto: ApprovalRequestDto): A2uiApprovalRequest = A2uiApprovalRequest(
        approvalId = dto.approval_id,
        taskId = dto.task_id,
        botId = dto.bot_id,
        title = dto.title,
        summary = dto.summary,
        riskLevel = dto.risk_level,
        actionDigestSha256 = dto.action_digest_sha256,
        workspaceRealPath = dto.workspace_real_path,
        expiresAt = dto.expires_at,
        options = dto.options,
    )

    private fun loadInitialRemoteState(): PersonalSessionState {
        val cached = runCatching {
            if (!ssotCacheFile.exists()) null
            else JarvisProtocol.decode<SsotProjectionCache>(ssotCacheFile.readText(Charsets.UTF_8))
        }.getOrNull() ?: return PersonalSessionState()
        return PersonalSessionState(
            messages = cached.messages,
            tasks = cached.tasks,
            connectionState = ConnectionState.Offline,
            hostLabel = cached.hostLabel.ifBlank { pairingStore.config.value.hostLabel },
            bots = cached.bots,
            activeBotId = cached.activeBotId,
            activeBotTarget = cached.activeBotId,
            pendingApprovals = cached.pendingApprovals,
            sessionEpoch = cached.sessionEpoch,
            lastSeqId = cached.lastSeqId,
            isUnknownOutcome = cached.unknownOutcomeTaskIds.isNotEmpty(),
            unknownOutcomeTaskIds = cached.unknownOutcomeTaskIds,
        )
    }

    private fun persistProjectionCache(state: PersonalSessionState) {
        runCatching {
            ssotCacheFile.parentFile?.mkdirs()
            val cache = SsotProjectionCache(
                sessionEpoch = state.sessionEpoch,
                lastSeqId = state.lastSeqId,
                hostLabel = state.hostLabel,
                bots = state.bots,
                activeBotId = state.activeBotId,
                messages = state.messages.takeLast(MAX_CACHED_MESSAGES),
                tasks = state.tasks.takeLast(MAX_CACHED_TASKS),
                pendingApprovals = state.pendingApprovals,
                unknownOutcomeTaskIds = state.unknownOutcomeTaskIds,
            )
            val json = JarvisProtocol.encode(cache)
            AtomicFiles.write(
                ssotCacheFile,
                json.toByteArray(Charsets.UTF_8),
                durable = false,
                temp = File(ssotCacheFile.parentFile, "${ssotCacheFile.name}.tmp"),
            )
        }
    }

    private suspend fun guardNoReverseMcpReentrancy() {
        check(!ReverseMcpBridge.isReentrancyActive()) {
            "REVERSE_MCP_REENTRANT_REJECTED: Reverse-MCP cannot invoke PersonalSessionPort"
        }
    }

    private fun guardNoReverseMcpReentrancySync() {
        check(!ReverseMcpBridge.isReentrancyActiveSync()) {
            "REVERSE_MCP_REENTRANT_REJECTED: Reverse-MCP cannot invoke PersonalSessionPort"
        }
    }

    companion object {
        const val STATUS_UNKNOWN_OUTCOME = "unknown_outcome"
        private const val MAX_CACHED_MESSAGES = 200
        private const val MAX_CACHED_TASKS = 100

        private val VALIDATION_ERROR_CODES = setOf(
            "MOBILE_FORBIDDEN",
            "MOBILE_BOT_NOT_FOUND",
            "MOBILE_BOT_AMBIGUOUS",
            "MOBILE_INVALID",
            "MOBILE_BOT_BUSY",
            "MOBILE_REQUEST_CONFLICT",
            "MOBILE_REQUEST_NOT_FOUND",
            "TASK_NOT_FOUND",
            "ADAPTER_UNAVAILABLE",
            "DEVICE_ID_MISMATCH",
            "APPROVAL_KEY_UNBOUND",
            "APPROVAL_SIGNATURE_INVALID",
            "APPROVAL_CAS_MISMATCH",
            "APPROVAL_CONFLICT",
            "APPROVAL_EXPIRED",
            "APPROVAL_NOT_PENDING",
            "APPROVAL_DECISION_INVALID",
            "APPROVAL_IN_PROGRESS",
            "WORKSPACE_SCOPE_INVALID",
            "WORKSPACE_SCOPE_DENIED",
            "WORKSPACE_CHANGED",
            "INVALID_MUTATION_ID",
            "MUTATION_CONFLICT",
            "MOBILE_UNAUTHORIZED",
            "E2EE_REQUIRED",
            "WS_DISCONNECTED",
            "REVERSE_MCP_REENTRANT_REJECTED",
            "REVERSE_MCP_ROLE_FORBIDDEN",
            "CLIENT_ROLE_FORBIDDEN",
        )

        fun normalizeDesktopStatus(status: String?, rawStatus: String? = null): String {
            val s = (status ?: rawStatus ?: "").trim().lowercase()
            return when (s) {
                "canceled", "cancelled" -> "cancelled"
                "done", "succeeded", "completed" -> "completed"
                "unknown_outcome", "interrupted", "blocked", "unconfirmed", "unknown" -> STATUS_UNKNOWN_OUTCOME
                else -> s.ifEmpty { "queued" }
            }
        }
    }
}
