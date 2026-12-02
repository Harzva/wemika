package com.wangzan101.mika.personal

import com.wangzan101.mika.core.personal.ConnectionState
import com.wangzan101.mika.core.personal.PersonalMessage
import com.wangzan101.mika.core.personal.PersonalState
import com.wangzan101.mika.core.personal.PersonalSystemException
import com.wangzan101.mika.core.personal.PersonalTask
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalPersonalSessionPortTest {
    @Test
    fun mapsLocalRuntimeStateAndControlsToPersonalSessionPort() = runTest(UnconfinedTestDispatcher()) {
        val personalState = MutableStateFlow(
            PersonalState(
                messages = listOf(PersonalMessage("m1", "user", "hello", 10L)),
                tasks = listOf(
                    PersonalTask("t1", "c1", "Active", "goal", "m1", 10L, status = "running"),
                    PersonalTask("t2", "c2", "Done", "goal2", "m1", 11L, status = "completed", delivered = true),
                ),
                summary = "sum",
                covered = 1,
            ),
        )
        val busy = MutableStateFlow(false)
        val error = MutableStateFlow<Throwable?>(null)
        val sent = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        var refreshes = 0
        var cleared = 0

        val port = LocalPersonalSessionPort(
            runtimeState = personalState,
            runtimeBusy = busy,
            runtimeError = error,
            clearRuntimeError = {
                cleared++
                error.value = null
            },
            onSend = { sent += it },
            onStop = { stopped += it },
            onRefresh = { refreshes++ },
            scope = backgroundScope,
        )

        val initial = port.state.value
        assertTrue(initial.isLocalIsolatedMode)
        assertEquals(ConnectionState.Offline, initial.connectionState)
        assertEquals("Local", initial.hostLabel)
        assertEquals(1, initial.messages.size)
        assertEquals(2, initial.tasks.size)
        assertEquals("sum", initial.summary)
        assertEquals(1, initial.covered)

        port.updateDraft("draft note")
        assertEquals("draft note", port.state.value.draftText)

        port.sendMessage("run check", targetBotId = "bot-1")
        assertEquals(listOf("run check"), sent)

        port.emergencyStop("t1")
        assertEquals(listOf("t1"), stopped)

        stopped.clear()
        port.emergencyStop(null)
        assertEquals(listOf("t1"), stopped)

        busy.value = true
        assertTrue(port.state.value.isBusy)

        error.value = PersonalSystemException("stop_not_ready", "not ready")
        assertEquals("not ready", port.state.value.errorMessage)
        assertEquals("stop_not_ready", port.state.value.errorSystemType)

        port.clearError()
        assertEquals(1, cleared)
        assertNull(port.state.value.errorMessage)
        assertNull(port.state.value.errorSystemType)

        port.refresh()
        assertEquals(1, refreshes)
    }
}
