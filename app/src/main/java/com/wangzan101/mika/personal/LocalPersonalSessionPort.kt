package com.wangzan101.mika.personal

import com.wangzan101.mika.core.personal.ApprovalDecision
import com.wangzan101.mika.core.personal.ConnectionState
import com.wangzan101.mika.core.personal.PersonalSessionPort
import com.wangzan101.mika.core.personal.PersonalSessionState
import com.wangzan101.mika.core.personal.PersonalState
import com.wangzan101.mika.core.personal.PersonalSystemException
import com.wangzan101.mika.core.personal.SignedApprovalProof
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * [PersonalSessionPort] backed by local isolated [PersonalRuntime] / [PersonalAgent].
 * Used directly by the `wechat` edition and as the isolated local fallback in `botStudio`.
 */
class LocalPersonalSessionPort internal constructor(
    private val runtimeState: StateFlow<PersonalState>,
    private val runtimeBusy: StateFlow<Boolean>,
    private val runtimeError: StateFlow<Throwable?>,
    private val clearRuntimeError: () -> Unit,
    private val onSend: suspend (String) -> Unit,
    private val onStop: (String) -> Unit,
    private val onRefresh: () -> Unit,
    scope: CoroutineScope,
) : PersonalSessionPort {

    constructor(
        runtime: PersonalRuntime,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    ) : this(
        runtimeState = runtime.state,
        runtimeBusy = runtime.agent.busy,
        runtimeError = runtime.error,
        clearRuntimeError = runtime::clearError,
        onSend = runtime::send,
        onStop = runtime::stop,
        onRefresh = runtime::refreshNow,
        scope = scope,
    )

    private val draftText = MutableStateFlow("")

    override val state: StateFlow<PersonalSessionState> = combine(
        runtimeState,
        runtimeBusy,
        runtimeError,
        draftText,
    ) { personal, busy, err, draft ->
        PersonalSessionState(
            messages = personal.messages,
            tasks = personal.tasks,
            summary = personal.summary,
            covered = personal.covered,
            connectionState = ConnectionState.Offline,
            hostLabel = LOCAL_HOST_LABEL,
            draftText = draft,
            isLocalIsolatedMode = true,
            isBusy = busy,
            errorMessage = err?.message,
            errorSystemType = (err as? PersonalSystemException)?.systemType,
        )
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = PersonalSessionState(
            messages = runtimeState.value.messages,
            tasks = runtimeState.value.tasks,
            summary = runtimeState.value.summary,
            covered = runtimeState.value.covered,
            connectionState = ConnectionState.Offline,
            hostLabel = LOCAL_HOST_LABEL,
            draftText = draftText.value,
            isLocalIsolatedMode = true,
            isBusy = runtimeBusy.value,
            errorMessage = runtimeError.value?.message,
            errorSystemType = (runtimeError.value as? PersonalSystemException)?.systemType,
        ),
    )

    override suspend fun sendMessage(text: String, targetBotId: String?) {
        onSend(text)
    }

    override fun updateDraft(text: String) {
        draftText.value = text
    }

    override suspend fun resolveApproval(
        approvalId: String,
        decision: ApprovalDecision,
        signedPayload: SignedApprovalProof?,
    ) {
        // Local PersonalAgent handles device confirmations via TaskService / DeskNeed.
    }

    override suspend fun emergencyStop(taskId: String?) {
        if (taskId != null) {
            onStop(taskId)
        } else {
            runtimeState.value.tasks
                .filterNot { it.terminal }
                .forEach { onStop(it.id) }
        }
    }

    override suspend fun switchMode(isolatedLocal: Boolean) {
        // Already running in physically isolated local mode.
    }

    override fun refresh() {
        onRefresh()
    }

    override fun clearError() {
        clearRuntimeError()
    }

    private companion object {
        const val LOCAL_HOST_LABEL = "Local"
    }
}
