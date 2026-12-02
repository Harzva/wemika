package com.wangzan101.mika.core.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PersonalSessionPortTest {
    @Test
    fun stateDefaultsMatchOptionABContract() {
        val state = PersonalSessionState()
        assertEquals(ConnectionState.Offline, state.connectionState)
        assertEquals(PersonalSessionState.PROTOCOL_JARVIS_V1, state.protocolVersion)
        assertEquals("jarvis.v1", state.protocolVersion)
        assertEquals(0L, state.sessionEpoch)
        assertEquals(0L, state.lastSeqId)
        assertFalse(state.isUnknownOutcome)
        assertEquals(emptySet<String>(), state.unknownOutcomeTaskIds)
        assertFalse(state.isLocalIsolatedMode)
        assertNull(state.desktopFrame)
        assertNull(state.activeBotId)
        assertNull(state.activeBotTarget)
        assertEquals(emptyList<BotRosterEntry>(), state.bots)
        assertEquals(emptyList<A2uiApprovalRequest>(), state.pendingApprovals)
    }

    @Test
    fun desktopFrameUsesStructuralEqualityAndHashCode() {
        val a = PersonalSessionState(desktopFrame = byteArrayOf(1, 2, 3, 4))
        val b = PersonalSessionState(desktopFrame = byteArrayOf(1, 2, 3, 4))
        val c = PersonalSessionState(desktopFrame = byteArrayOf(1, 2, 3, 5))
        val d = PersonalSessionState(desktopFrame = null)

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
        assertNotEquals(a, d)
    }
}
