package com.wangzan101.mika.core.personal

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/** Connection status between the mobile Jarvis window and the authoritative host. */
enum class ConnectionState { Connecting, Online, Offline, Paused }

/** Host-grouped bot entry exposed for the 45-Bot roster and `@Bot` dispatch. */
@Serializable
data class BotRosterEntry(
    val id: String,
    val name: String,
    val hostId: String = "",
    val hostLabel: String = "",
    val kind: String = "",
    val status: String = "",
    val isPrimary: Boolean = false,
    val isRemoteNode: Boolean = false,
    val capabilities: List<String> = emptyList(),
)

/** Decision sent back to the host for an A2UI approval request. */
enum class ApprovalDecision { Approve, Deny }

/** Pending A2UI approval request issued by the desktop host (`FrontDesk`/`DeskNeed`). */
@Serializable
data class A2uiApprovalRequest(
    val approvalId: String,
    val taskId: String,
    val botId: String,
    val title: String,
    val summary: String,
    val riskLevel: String,
    val actionDigestSha256: String,
    val workspaceRealPath: String,
    val expiresAt: Long,
    val options: List<String> = listOf("approve", "deny"),
)

/** Hardware-backed ECDSA P-256 signature proof for CAS A2UI approval resolution. */
@Serializable
data class SignedApprovalProof(
    val deviceId: String,
    val signatureB64: String,
    val clientMutationId: String,
    val keyId: String? = null,
    val algorithm: String = "SHA256withECDSA",
)

/**
 * Immutable session state observed by the single-window Personal/Jarvis UI.
 * Reuses immutable [PersonalMessage] and [PersonalTask] from [PersonalAgent.kt],
 * and carries Option A + Option B forward-compatible protocol fields.
 */
data class PersonalSessionState(
    val messages: List<PersonalMessage> = emptyList(),
    val tasks: List<PersonalTask> = emptyList(),
    val summary: String = "",
    val covered: Int = 0,
    val connectionState: ConnectionState = ConnectionState.Offline,
    val hostLabel: String = "",
    val bots: List<BotRosterEntry> = emptyList(),
    val activeBotId: String? = null,
    val activeBotTarget: String? = null,
    val pendingApprovals: List<A2uiApprovalRequest> = emptyList(),
    val draftText: String = "",
    val isLocalIsolatedMode: Boolean = false,
    val desktopFrame: ByteArray? = null,
    val isBusy: Boolean = false,
    val errorMessage: String? = null,
    val errorSystemType: String? = null,
    // Option A + Option B forward-compatibility fields:
    val sessionEpoch: Long = 0L,
    val lastSeqId: Long = 0L,
    val isUnknownOutcome: Boolean = false,
    val unknownOutcomeTaskIds: Set<String> = emptySet(),
    val protocolVersion: String = PROTOCOL_JARVIS_V1,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PersonalSessionState) return false
        return messages == other.messages &&
            tasks == other.tasks &&
            summary == other.summary &&
            covered == other.covered &&
            connectionState == other.connectionState &&
            hostLabel == other.hostLabel &&
            bots == other.bots &&
            activeBotId == other.activeBotId &&
            activeBotTarget == other.activeBotTarget &&
            pendingApprovals == other.pendingApprovals &&
            draftText == other.draftText &&
            isLocalIsolatedMode == other.isLocalIsolatedMode &&
            desktopFrame.contentEquals(other.desktopFrame) &&
            isBusy == other.isBusy &&
            errorMessage == other.errorMessage &&
            errorSystemType == other.errorSystemType &&
            sessionEpoch == other.sessionEpoch &&
            lastSeqId == other.lastSeqId &&
            isUnknownOutcome == other.isUnknownOutcome &&
            unknownOutcomeTaskIds == other.unknownOutcomeTaskIds &&
            protocolVersion == other.protocolVersion
    }

    override fun hashCode(): Int {
        var result = messages.hashCode()
        result = 31 * result + tasks.hashCode()
        result = 31 * result + summary.hashCode()
        result = 31 * result + covered
        result = 31 * result + connectionState.hashCode()
        result = 31 * result + hostLabel.hashCode()
        result = 31 * result + bots.hashCode()
        result = 31 * result + (activeBotId?.hashCode() ?: 0)
        result = 31 * result + (activeBotTarget?.hashCode() ?: 0)
        result = 31 * result + pendingApprovals.hashCode()
        result = 31 * result + draftText.hashCode()
        result = 31 * result + isLocalIsolatedMode.hashCode()
        result = 31 * result + (desktopFrame?.contentHashCode() ?: 0)
        result = 31 * result + isBusy.hashCode()
        result = 31 * result + (errorMessage?.hashCode() ?: 0)
        result = 31 * result + (errorSystemType?.hashCode() ?: 0)
        result = 31 * result + sessionEpoch.hashCode()
        result = 31 * result + lastSeqId.hashCode()
        result = 31 * result + isUnknownOutcome.hashCode()
        result = 31 * result + unknownOutcomeTaskIds.hashCode()
        result = 31 * result + protocolVersion.hashCode()
        return result
    }

    companion object {
        const val PROTOCOL_JARVIS_V1 = "jarvis.v1"
    }
}

/**
 * Port separating the Personal/Jarvis UI from local (`LocalPersonalSessionPort`)
 * vs. remote Desktop-Authoritative SSOT (`BotStudioSessionPort`) implementations.
 */
interface PersonalSessionPort {
    val state: StateFlow<PersonalSessionState>
    suspend fun sendMessage(text: String, targetBotId: String? = null)
    fun updateDraft(text: String)
    suspend fun resolveApproval(
        approvalId: String,
        decision: ApprovalDecision,
        signedPayload: SignedApprovalProof? = null,
    )
    suspend fun emergencyStop(taskId: String? = null)
    suspend fun switchMode(isolatedLocal: Boolean)
    fun refresh()
    fun clearError() {}
}
