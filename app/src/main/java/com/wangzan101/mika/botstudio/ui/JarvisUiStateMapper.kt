package com.wangzan101.mika.botstudio.ui

import com.wangzan101.mika.botstudio.BotStudioSessionPort
import com.wangzan101.mika.botstudio.PairingConfig
import com.wangzan101.mika.botstudio.PairingRole
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.core.frontdesk.DeskStep
import com.wangzan101.mika.core.frontdesk.DeskTaskPhase
import com.wangzan101.mika.core.frontdesk.DeskTaskView
import com.wangzan101.mika.core.personal.A2uiApprovalRequest
import com.wangzan101.mika.core.personal.BotRosterEntry
import com.wangzan101.mika.core.personal.ConnectionState
import com.wangzan101.mika.core.personal.PersonalSessionState
import com.wangzan101.mika.core.personal.PersonalTask
import com.wangzan101.mika.settings.AccessibilityState
import com.wangzan101.mika.settings.Prerequisites
import com.wangzan101.mika.settings.SystemStatus

enum class PhoneBotBadgeState {
    Hidden,
    Active,
    PausedByPhone,
    RevokedByDesktop,
    NeedsPermission,
}

enum class JarvisHealthBadge {
    Unpaired,
    Connecting,
    OnlineLan,
    OnlineTailscale,
    Offline,
    Paused,
    SleepWarning,
    UnknownOutcome,
    LocalIsolated,
}

data class JarvisHeaderUi(
    val badge: JarvisHealthBadge,
    val statusLabel: String,
    val transportLabel: String?,
    val hostLabel: String,
    val activeBot: BotRosterEntry?,
    val isPaired: Boolean,
    val isOnline: Boolean,
    val hasSleepWarning: Boolean,
    val hasUnknownOutcome: Boolean,
    val busyTaskCount: Int,
    val pendingApprovalCount: Int,
    val role: PairingRole = PairingRole.Client,
    val phoneBotState: PhoneBotBadgeState = PhoneBotBadgeState.Hidden,
    val isClientEnabled: Boolean = true,
)

/**
 * Pure-Kotlin mapper from [PersonalSessionState] + [PairingConfig] to Jarvis UI models.
 */
object JarvisUiStateMapper {

    fun mapHeaderUi(
        state: PersonalSessionState,
        pairing: PairingConfig,
        phoneControlReady: Boolean = true,
    ): JarvisHeaderUi {
        val activeBot = resolveActiveBot(state)
        val hasSleepWarning = isSleepWarning(state)
        val hasUnknown = state.isUnknownOutcome || state.unknownOutcomeTaskIds.isNotEmpty()
        val transport = PairingLinkNormalizer.classifyOrigin(pairing.origin, state.hostLabel)
        val transportLabel = when (transport) {
            NetworkTransport.Tailscale -> JarvisUiCopy.TRANSPORT_TAILSCALE
            NetworkTransport.Lan -> JarvisUiCopy.TRANSPORT_LAN
            NetworkTransport.Unknown -> null
        }

        val badge = when {
            state.isLocalIsolatedMode -> JarvisHealthBadge.LocalIsolated
            !pairing.paired -> JarvisHealthBadge.Unpaired
            hasSleepWarning && state.connectionState != ConnectionState.Online -> JarvisHealthBadge.SleepWarning
            state.connectionState == ConnectionState.Connecting -> JarvisHealthBadge.Connecting
            state.connectionState == ConnectionState.Paused -> JarvisHealthBadge.Paused
            state.connectionState == ConnectionState.Offline -> JarvisHealthBadge.Offline
            hasUnknown -> JarvisHealthBadge.UnknownOutcome
            transport == NetworkTransport.Tailscale -> JarvisHealthBadge.OnlineTailscale
            else -> JarvisHealthBadge.OnlineLan
        }

        val statusLabel = when (badge) {
            JarvisHealthBadge.LocalIsolated -> JarvisUiCopy.STATUS_LOCAL_ISOLATED
            JarvisHealthBadge.Unpaired -> JarvisUiCopy.STATUS_UNPAIRED
            JarvisHealthBadge.Connecting -> JarvisUiCopy.STATUS_CONNECTING
            JarvisHealthBadge.Paused -> JarvisUiCopy.STATUS_PAUSED
            JarvisHealthBadge.SleepWarning -> JarvisUiCopy.STATUS_SLEEP_8S
            JarvisHealthBadge.Offline -> JarvisUiCopy.STATUS_OFFLINE
            JarvisHealthBadge.UnknownOutcome -> JarvisUiCopy.STATUS_UNKNOWN_OUTCOME
            JarvisHealthBadge.OnlineTailscale -> "${JarvisUiCopy.STATUS_ONLINE} · ${JarvisUiCopy.TRANSPORT_TAILSCALE}"
            JarvisHealthBadge.OnlineLan -> if (transportLabel != null) {
                "${JarvisUiCopy.STATUS_ONLINE} · $transportLabel"
            } else {
                JarvisUiCopy.STATUS_ONLINE
            }
        }

        val hostLabel = state.hostLabel.ifBlank { pairing.hostLabel }
        val busyTaskCount = state.tasks.count { !it.terminal }
        val role = if (pairing.paired) pairing.role else PairingRole.Client
        val isClientEnabled = !pairing.paired || state.isLocalIsolatedMode || role != PairingRole.PhoneBot
        val phoneBotState = when {
            state.isLocalIsolatedMode || !pairing.paired || role == PairingRole.Client -> PhoneBotBadgeState.Hidden
            !pairing.desktopPhoneBotAllowed -> PhoneBotBadgeState.RevokedByDesktop
            !pairing.phoneBotEnabled -> PhoneBotBadgeState.PausedByPhone
            !phoneControlReady -> PhoneBotBadgeState.NeedsPermission
            else -> PhoneBotBadgeState.Active
        }

        return JarvisHeaderUi(
            badge = badge,
            statusLabel = statusLabel,
            transportLabel = transportLabel,
            hostLabel = hostLabel,
            activeBot = activeBot,
            isPaired = pairing.paired,
            isOnline = state.connectionState == ConnectionState.Online && !state.isLocalIsolatedMode,
            hasSleepWarning = hasSleepWarning,
            hasUnknownOutcome = hasUnknown,
            busyTaskCount = busyTaskCount,
            pendingApprovalCount = state.pendingApprovals.size,
            role = role,
            phoneBotState = phoneBotState,
            isClientEnabled = isClientEnabled,
        )
    }

    fun isPhoneControlReady(status: SystemStatus?): Boolean {
        if (status == null) return false
        return status.sdkInt >= Prerequisites.MIN_SDK &&
            status.accessibility == AccessibilityState.On &&
            status.builtinShell == BuiltinShellStatus.Running
    }

    fun shouldShowPhoneBotOnlyBanner(state: PersonalSessionState, pairing: PairingConfig): Boolean =
        !state.isLocalIsolatedMode && pairing.paired && pairing.role == PairingRole.PhoneBot

    fun shouldShowPhoneBotPermissionsBanner(
        state: PersonalSessionState,
        pairing: PairingConfig,
        phoneControlReady: Boolean,
    ): Boolean = !state.isLocalIsolatedMode && pairing.effectivePhoneBotActive && !phoneControlReady

    fun resolveDualModeSelection(clientChecked: Boolean, phoneBotChecked: Boolean): PairingRole? = when {
        clientChecked && phoneBotChecked -> PairingRole.Dual
        clientChecked -> PairingRole.Client
        phoneBotChecked -> PairingRole.PhoneBot
        else -> null
    }

    fun shouldShowPermissionChecklist(selectedRole: PairingRole): Boolean =
        selectedRole != PairingRole.Client

    fun resolveActiveBot(state: PersonalSessionState): BotRosterEntry? {
        val targetId = state.activeBotId ?: state.activeBotTarget
        return targetId?.let { id -> state.bots.firstOrNull { it.id == id } }
            ?: state.bots.firstOrNull { it.isPrimary }
    }

    fun isSleepWarning(state: PersonalSessionState): Boolean =
        state.errorSystemType == "heartbeat_timeout"

    fun shouldShowOfflineDraftBanner(state: PersonalSessionState): Boolean {
        if (state.isLocalIsolatedMode) return false
        val disconnected = state.connectionState == ConnectionState.Offline || state.connectionState == ConnectionState.Paused
        return disconnected && (state.draftText.isNotBlank() || state.errorSystemType == "offline_draft")
    }

    fun shouldShowUnknownOutcomeBanner(state: PersonalSessionState): Boolean =
        !state.isLocalIsolatedMode && (state.isUnknownOutcome || state.unknownOutcomeTaskIds.isNotEmpty())

    fun unknownOutcomeDismissKey(state: PersonalSessionState): String? {
        if (!shouldShowUnknownOutcomeBanner(state)) return null
        val sortedTaskIds = state.unknownOutcomeTaskIds.sorted().joinToString(",")
        val unknownTaskCount = state.tasks.count { it.status == BotStudioSessionPort.STATUS_UNKNOWN_OUTCOME }
        return "${state.sessionEpoch}|$sortedTaskIds|${state.isUnknownOutcome}|$unknownTaskCount"
    }

    fun shouldShowUnknownOutcomeBanner(state: PersonalSessionState, dismissedKey: String?): Boolean =
        shouldShowUnknownOutcomeBanner(state) && unknownOutcomeDismissKey(state) != dismissedKey

    fun shouldShowPopupErrorDialog(systemType: String?, message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        return when (systemType) {
            "offline_draft", "heartbeat_timeout", "phonebot_only", BotStudioSessionPort.STATUS_UNKNOWN_OUTCOME -> false
            else -> true
        }
    }

    fun mapActiveTasksToDeskViews(
        tasks: List<PersonalTask>,
        bots: List<BotRosterEntry>,
        unknownOutcomeIds: Set<String> = emptySet(),
    ): List<DeskTaskView> {
        val botById = bots.associateBy { it.id }
        return tasks.filter { !it.terminal || it.status == BotStudioSessionPort.STATUS_UNKNOWN_OUTCOME || it.id in unknownOutcomeIds }
            .map { task ->
                val isUnknown = task.status == BotStudioSessionPort.STATUS_UNKNOWN_OUTCOME || task.id in unknownOutcomeIds
                val phase = when {
                    isUnknown -> DeskTaskPhase.NeedsYou
                    task.status == "needs_you" || task.status == "paused" -> DeskTaskPhase.NeedsYou
                    task.status == "queued" -> DeskTaskPhase.Queued
                    else -> DeskTaskPhase.Running
                }
                val botName = botById[task.conversationId]?.name ?: task.title.ifBlank { task.conversationId.ifBlank { "Task" } }
                val stepText = when {
                    isUnknown -> task.detail.ifBlank { JarvisUiCopy.STATUS_UNKNOWN_OUTCOME }
                    task.detail.isNotBlank() -> task.detail
                    else -> task.status
                }
                DeskTaskView(
                    taskId = task.id,
                    title = botName,
                    state = phase,
                    line = stepText,
                    position = null,
                    goal = task.goal.takeIf { it.isNotBlank() },
                    startedAt = task.at.takeIf { it > 0L },
                    updatedAt = task.at,
                    steps = listOf(DeskStep(stepText, task.at.coerceAtLeast(0L))),
                )
            }
    }

    fun formatApprovalExpiry(expiresAtMs: Long, nowMs: Long): String {
        if (expiresAtMs <= 0L) return ""
        val remainingSec = ((expiresAtMs - nowMs) / 1_000L)
        if (remainingSec <= 0L) return JarvisUiCopy.APPROVAL_EXPIRED
        val mins = remainingSec / 60L
        val secs = remainingSec % 60L
        return if (mins > 0L) "${mins}m ${secs}s" else "${secs}s"
    }

    fun isHighOrMediumRisk(approval: A2uiApprovalRequest): Boolean {
        return when (approval.riskLevel.trim().lowercase()) {
            "low", "safe", "none" -> false
            else -> true
        }
    }
}
