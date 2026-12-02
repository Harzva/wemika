package com.wangzan101.mika.botstudio

import com.wangzan101.mika.botstudio.ui.JarvisHealthBadge
import com.wangzan101.mika.botstudio.ui.JarvisUiCopy
import com.wangzan101.mika.botstudio.ui.JarvisUiStateMapper
import com.wangzan101.mika.botstudio.ui.PhoneBotBadgeState
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.core.frontdesk.DeskTaskPhase
import com.wangzan101.mika.core.personal.A2uiApprovalRequest
import com.wangzan101.mika.core.personal.BotRosterEntry
import com.wangzan101.mika.core.personal.ConnectionState
import com.wangzan101.mika.core.personal.PersonalSessionState
import com.wangzan101.mika.core.personal.PersonalTask
import com.wangzan101.mika.settings.AccessibilityState
import com.wangzan101.mika.settings.SystemStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JarvisUiStateMapperTest {

    @Test fun mapsLanTailscaleSleepUnknownOutcomeAndIsolatedLocalBadges() {
        val bot = BotRosterEntry(id = "bot-1", name = "Jarvis", hostId = "h1", hostLabel = "Studio", isPrimary = true, status = "online")
        val tailscalePairing = PairingConfig(paired = true, origin = "https://100.77.1.5:3847", hostLabel = "Studio")
        val lanPairing = PairingConfig(paired = true, origin = "https://192.168.1.5:3847", hostLabel = "Studio")

        val tsOnline = JarvisUiStateMapper.mapHeaderUi(
            PersonalSessionState(connectionState = ConnectionState.Online, bots = listOf(bot), activeBotId = "bot-1"),
            tailscalePairing,
        )
        assertEquals(JarvisHealthBadge.OnlineTailscale, tsOnline.badge)
        assertEquals("Online · Tailscale", tsOnline.statusLabel)
        assertEquals("bot-1", tsOnline.activeBot?.id)

        val lanOnline = JarvisUiStateMapper.mapHeaderUi(
            PersonalSessionState(connectionState = ConnectionState.Online, bots = listOf(bot), activeBotId = "bot-1"),
            lanPairing,
        )
        assertEquals(JarvisHealthBadge.OnlineLan, lanOnline.badge)
        assertEquals("Online · LAN", lanOnline.statusLabel)

        val sleepWarn = JarvisUiStateMapper.mapHeaderUi(
            PersonalSessionState(connectionState = ConnectionState.Offline, errorSystemType = "heartbeat_timeout"),
            lanPairing,
        )
        assertEquals(JarvisHealthBadge.SleepWarning, sleepWarn.badge)
        assertTrue(sleepWarn.hasSleepWarning)

        val local = JarvisUiStateMapper.mapHeaderUi(
            PersonalSessionState(connectionState = ConnectionState.Offline, isLocalIsolatedMode = true),
            lanPairing,
        )
        assertEquals(JarvisHealthBadge.LocalIsolated, local.badge)
    }

    @Test fun offlineDraftAndUnknownOutcomeBannersSuppressBlockingErrorPopups() {
        val offlineWithDraft = PersonalSessionState(
            connectionState = ConnectionState.Offline,
            draftText = "unsent command",
            errorSystemType = "offline_draft",
            errorMessage = "Desktop is offline.",
            isLocalIsolatedMode = false,
        )
        assertTrue(JarvisUiStateMapper.shouldShowOfflineDraftBanner(offlineWithDraft))
        assertFalse(JarvisUiStateMapper.shouldShowPopupErrorDialog(offlineWithDraft.errorSystemType, offlineWithDraft.errorMessage))

        val unknownState = PersonalSessionState(
            connectionState = ConnectionState.Offline,
            isUnknownOutcome = true,
            unknownOutcomeTaskIds = setOf("task-1"),
            errorSystemType = BotStudioSessionPort.STATUS_UNKNOWN_OUTCOME,
            errorMessage = "Unknown outcome",
        )
        assertTrue(JarvisUiStateMapper.shouldShowUnknownOutcomeBanner(unknownState))
        assertFalse(JarvisUiStateMapper.shouldShowPopupErrorDialog(unknownState.errorSystemType, unknownState.errorMessage))

        val isolated = offlineWithDraft.copy(isLocalIsolatedMode = true)
        assertFalse(JarvisUiStateMapper.shouldShowOfflineDraftBanner(isolated))
        assertFalse(JarvisUiStateMapper.shouldShowUnknownOutcomeBanner(unknownState.copy(isLocalIsolatedMode = true)))
    }

    @Test fun mapsActiveAndUnknownOutcomeTasksToDeskViews() {
        val bots = listOf(BotRosterEntry(id = "gpu", name = "GpuNode", hostLabel = "4090"))
        val tasks = listOf(
            PersonalTask("t1", "gpu", "gpu", "", "", 1_000L, status = "running", detail = "Compiling"),
            PersonalTask("t2", "gpu", "gpu", "", "", 2_000L, status = "unknown_outcome", detail = "Heartbeat timeout"),
            PersonalTask("t3", "gpu", "gpu", "", "", 3_000L, status = "completed", detail = "Done"),
        )
        val views = JarvisUiStateMapper.mapActiveTasksToDeskViews(tasks, bots, setOf("t2"))
        assertEquals(2, views.size)
        assertEquals(DeskTaskPhase.Running, views[0].state)
        assertEquals("GpuNode", views[0].title)
        assertEquals(DeskTaskPhase.NeedsYou, views[1].state)
    }

    @Test fun formatsApprovalExpiryAndRiskClassification() {
        assertEquals("1m 30s", JarvisUiStateMapper.formatApprovalExpiry(expiresAtMs = 100_000L, nowMs = 10_000L))
        assertEquals(JarvisUiCopy.APPROVAL_EXPIRED, JarvisUiStateMapper.formatApprovalExpiry(expiresAtMs = 10_000L, nowMs = 10_000L))
        assertTrue(
            JarvisUiStateMapper.isHighOrMediumRisk(
                A2uiApprovalRequest("a1", "t1", "b1", "Exec", "rm", "high", "d", "/w", 999L),
            ),
        )
        assertFalse(
            JarvisUiStateMapper.isHighOrMediumRisk(
                A2uiApprovalRequest("a2", "t1", "b1", "Read", "ls", "low", "d", "/w", 999L),
            ),
        )
    }

    @Test fun unknownOutcomeBannerDismissesForSnapshotAndReappearsOnNewUnknownEvent() {
        val base = PersonalSessionState(connectionState = ConnectionState.Online, sessionEpoch = 3L)
        assertNull(JarvisUiStateMapper.unknownOutcomeDismissKey(base))
        assertFalse(JarvisUiStateMapper.shouldShowUnknownOutcomeBanner(base, dismissedKey = null))

        val interrupted = base.copy(
            connectionState = ConnectionState.Offline,
            isUnknownOutcome = true,
            unknownOutcomeTaskIds = setOf("task-1"),
            tasks = listOf(PersonalTask("task-1", "b1", "Bot", "", "", 1_000L, status = "unknown_outcome")),
            errorMessage = "Connection lost",
            errorSystemType = BotStudioSessionPort.STATUS_UNKNOWN_OUTCOME,
        )
        val firstKey = JarvisUiStateMapper.unknownOutcomeDismissKey(interrupted)
        assertNotNull(firstKey)
        assertTrue(JarvisUiStateMapper.shouldShowUnknownOutcomeBanner(interrupted, dismissedKey = null))

        // After clicking Dismiss: clearError() clears errorMessage/errorSystemType while unknownOutcome flags remain;
        // UI hides the banner because dismissedKey matches firstKey.
        val afterClearError = interrupted.copy(errorMessage = null, errorSystemType = null)
        assertEquals(firstKey, JarvisUiStateMapper.unknownOutcomeDismissKey(afterClearError))
        assertFalse(JarvisUiStateMapper.shouldShowUnknownOutcomeBanner(afterClearError, dismissedKey = firstKey))

        // Switching to isolated local mode yields null key and hides banner.
        assertNull(JarvisUiStateMapper.unknownOutcomeDismissKey(afterClearError.copy(isLocalIsolatedMode = true)))

        // A new unknown_outcome task or new sessionEpoch invalidates dismissedKey and shows the banner again.
        val secondUnknown = afterClearError.copy(
            unknownOutcomeTaskIds = setOf("task-1", "task-2"),
            tasks = afterClearError.tasks + PersonalTask("task-2", "b1", "Bot", "", "", 2_000L, status = "unknown_outcome"),
        )
        assertTrue(JarvisUiStateMapper.shouldShowUnknownOutcomeBanner(secondUnknown, dismissedKey = firstKey))

        val nextEpoch = afterClearError.copy(sessionEpoch = 4L)
        assertTrue(JarvisUiStateMapper.shouldShowUnknownOutcomeBanner(nextEpoch, dismissedKey = firstKey))
    }

    @Test fun mapsDualModePhoneBotBadgeStatesPermissionsAndBanners() {
        val online = PersonalSessionState(connectionState = ConnectionState.Online)

        // Client mode hides PhoneBot toggle and permission checklist completely
        val clientPairing = PairingConfig(paired = true, origin = "https://192.168.1.5:3847", role = PairingRole.Client)
        val clientHeader = JarvisUiStateMapper.mapHeaderUi(online, clientPairing, phoneControlReady = false)
        assertEquals(PairingRole.Client, clientHeader.role)
        assertEquals(PhoneBotBadgeState.Hidden, clientHeader.phoneBotState)
        assertTrue(clientHeader.isClientEnabled)
        assertFalse(JarvisUiStateMapper.shouldShowPermissionChecklist(PairingRole.Client))
        assertFalse(JarvisUiStateMapper.shouldShowPhoneBotOnlyBanner(online, clientPairing))
        assertFalse(JarvisUiStateMapper.shouldShowPhoneBotPermissionsBanner(online, clientPairing, phoneControlReady = false))

        // PhoneBot-only mode disables client UI and displays PhoneBot-only banner
        val pbActivePairing = PairingConfig(
            paired = true,
            origin = "https://192.168.1.5:3847",
            role = PairingRole.PhoneBot,
            phoneBotEnabled = true,
            desktopPhoneBotAllowed = true,
        )
        val pbReadyHeader = JarvisUiStateMapper.mapHeaderUi(online, pbActivePairing, phoneControlReady = true)
        assertEquals(PhoneBotBadgeState.Active, pbReadyHeader.phoneBotState)
        assertFalse(pbReadyHeader.isClientEnabled)
        assertTrue(JarvisUiStateMapper.shouldShowPhoneBotOnlyBanner(online, pbActivePairing))
        assertFalse(JarvisUiStateMapper.shouldShowPhoneBotPermissionsBanner(online, pbActivePairing, phoneControlReady = true))
        assertFalse(JarvisUiStateMapper.shouldShowPopupErrorDialog("phonebot_only", "PhoneBot-only mode active"))

        val pbNeedsPermHeader = JarvisUiStateMapper.mapHeaderUi(online, pbActivePairing, phoneControlReady = false)
        assertEquals(PhoneBotBadgeState.NeedsPermission, pbNeedsPermHeader.phoneBotState)
        assertTrue(JarvisUiStateMapper.shouldShowPhoneBotPermissionsBanner(online, pbActivePairing, phoneControlReady = false))

        // Dual mode: PausedByPhone vs RevokedByDesktop vs Isolated Local
        val dualPaused = pbActivePairing.copy(role = PairingRole.Dual, phoneBotEnabled = false, desktopPhoneBotAllowed = true)
        val dualPausedHeader = JarvisUiStateMapper.mapHeaderUi(online, dualPaused, phoneControlReady = true)
        assertEquals(PhoneBotBadgeState.PausedByPhone, dualPausedHeader.phoneBotState)
        assertTrue(dualPausedHeader.isClientEnabled)

        val dualRevoked = pbActivePairing.copy(role = PairingRole.Dual, phoneBotEnabled = true, desktopPhoneBotAllowed = false)
        val dualRevokedHeader = JarvisUiStateMapper.mapHeaderUi(online, dualRevoked, phoneControlReady = true)
        assertEquals(PhoneBotBadgeState.RevokedByDesktop, dualRevokedHeader.phoneBotState)

        val isolatedHeader = JarvisUiStateMapper.mapHeaderUi(online.copy(isLocalIsolatedMode = true), pbActivePairing, phoneControlReady = true)
        assertEquals(PhoneBotBadgeState.Hidden, isolatedHeader.phoneBotState)
        assertTrue(isolatedHeader.isClientEnabled)

        // Dual downgrade selection & permission readiness check
        assertEquals(PairingRole.Dual, JarvisUiStateMapper.resolveDualModeSelection(true, true))
        assertEquals(PairingRole.Client, JarvisUiStateMapper.resolveDualModeSelection(true, false))
        assertEquals(PairingRole.PhoneBot, JarvisUiStateMapper.resolveDualModeSelection(false, true))
        assertNull(JarvisUiStateMapper.resolveDualModeSelection(false, false))
        assertTrue(JarvisUiStateMapper.shouldShowPermissionChecklist(PairingRole.Dual))
        assertTrue(JarvisUiStateMapper.shouldShowPermissionChecklist(PairingRole.PhoneBot))

        assertFalse(JarvisUiStateMapper.isPhoneControlReady(null))
        assertFalse(
            JarvisUiStateMapper.isPhoneControlReady(
                SystemStatus(sdkInt = 34, builtinShell = BuiltinShellStatus.Running, accessibility = AccessibilityState.Off, notificationsAllowed = true),
            ),
        )
        assertFalse(
            JarvisUiStateMapper.isPhoneControlReady(
                SystemStatus(sdkInt = 34, builtinShell = BuiltinShellStatus.NotPaired, accessibility = AccessibilityState.On, notificationsAllowed = true),
            ),
        )
        assertTrue(
            JarvisUiStateMapper.isPhoneControlReady(
                SystemStatus(sdkInt = 34, builtinShell = BuiltinShellStatus.Running, accessibility = AccessibilityState.On, notificationsAllowed = true),
            ),
        )
    }
}
