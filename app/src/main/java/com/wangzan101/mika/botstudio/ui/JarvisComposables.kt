package com.wangzan101.mika.botstudio.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import com.wangzan101.mika.botstudio.BotStudioSessionPort
import com.wangzan101.mika.botstudio.PairingConfig
import com.wangzan101.mika.chat.ui.CardButton
import com.wangzan101.mika.chat.ui.DeskTray
import com.wangzan101.mika.chat.ui.NeedCard
import com.wangzan101.mika.chat.ui.ZoomableFrame
import com.wangzan101.mika.core.frontdesk.DeskTaskView
import com.wangzan101.mika.core.personal.A2uiApprovalRequest
import com.wangzan101.mika.core.personal.ApprovalDecision
import com.wangzan101.mika.core.personal.BotRosterEntry
import com.wangzan101.mika.core.personal.PersonalSessionState
import com.wangzan101.mika.personal.PersonalPhonePreview
import com.wangzan101.mika.ui.components.ActivitySizedDialog
import com.wangzan101.mika.ui.components.BarIconButton
import com.wangzan101.mika.ui.components.GlassBackdrop
import com.wangzan101.mika.ui.components.MikaCard
import com.wangzan101.mika.ui.components.MikaLogo
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.components.PillTone
import com.wangzan101.mika.ui.components.SegmentedControl
import com.wangzan101.mika.ui.components.StatusPill
import com.wangzan101.mika.ui.components.cardSurface
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaSpace
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Top status capsule & progressive-disclosure control strip for Bot Studio Jarvis mode
 * (and Isolated Local Mode toggle).
 */
@Composable
internal fun JarvisTopBar(
    sessionState: PersonalSessionState,
    pairingConfig: PairingConfig,
    pipExpanded: Boolean,
    onOpenDrawer: () -> Unit,
    onOpenProfile: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenBotDrawer: () -> Unit,
    onTogglePip: () -> Unit,
    onToggleLocalMode: () -> Unit,
    onEmergencyStop: () -> Unit,
    phoneControlReady: Boolean = true,
    onTogglePhoneBot: (Boolean) -> Unit = {},
) {
    val c = MikaTheme.colors
    val header = remember(sessionState, pairingConfig, phoneControlReady) {
        JarvisUiStateMapper.mapHeaderUi(sessionState, pairingConfig, phoneControlReady)
    }

    val (pillBg, pillFg, dotColor) = when (header.badge) {
        JarvisHealthBadge.OnlineLan,
        JarvisHealthBadge.OnlineTailscale -> Triple(c.okSoft, c.ok, c.ok)
        JarvisHealthBadge.Connecting -> Triple(c.accentSoft, c.accent, c.accent)
        JarvisHealthBadge.SleepWarning,
        JarvisHealthBadge.UnknownOutcome,
        JarvisHealthBadge.Paused -> Triple(c.warnSoft, c.warn, c.warnSolid)
        JarvisHealthBadge.LocalIsolated -> Triple(c.accentSoft, c.accent, c.accent)
        JarvisHealthBadge.Unpaired,
        JarvisHealthBadge.Offline -> Triple(c.neutralSoft, c.ink2, c.ink3)
    }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = MikaSpace.Page, vertical = 6.dp)
            .testTag("jarvis-top-bar"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BarIconButton(MikaIcons.Menu, JarvisUiCopy.ACTION_OPEN_DRAWER, onOpenDrawer)

            // Status Capsule (tap to open Pairing / Host inspector)
            Row(
                Modifier
                    .weight(1f)
                    .heightIn(min = 36.dp)
                    .clip(MikaShapes.Pill)
                    .background(pillBg)
                    .clickable(role = Role.Button, onClick = onOpenPairing)
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .testTag("jarvis-status-capsule"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(8.dp).background(dotColor, CircleShape))
                Text(
                    text = header.statusLabel,
                    style = MikaType.Caption.copy(fontWeight = FontWeight.SemiBold),
                    color = pillFg,
                    maxLines = 1,
                )
                if (header.hostLabel.isNotBlank() && !sessionState.isLocalIsolatedMode) {
                    Text(
                        text = "· ${header.hostLabel}",
                        style = MikaType.Hint,
                        color = c.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }

            // Profile / Activity button (keeps personal-profile testTag accessible)
            Box(
                Modifier
                    .size(36.dp)
                    .cardSurface(c, CircleShape)
                    .clip(CircleShape)
                    .testTag("personal-profile")
                    .clickable(role = Role.Button, onClick = onOpenProfile),
                contentAlignment = Alignment.Center,
            ) {
                MikaLogo(28.dp, corner = 14.dp)
            }

            // Prominent P0 Emergency Stop when busy, tasks active, or wireless PhoneBot active in Jarvis mode
            if (!sessionState.isLocalIsolatedMode &&
                (sessionState.isBusy || header.busyTaskCount > 0 || header.phoneBotState == PhoneBotBadgeState.Active)
            ) {
                Row(
                    Modifier
                        .heightIn(min = 36.dp)
                        .clip(MikaShapes.Pill)
                        .background(c.badSoft)
                        .border(0.5.dp, c.bad.copy(alpha = 0.45f), MikaShapes.Pill)
                        .clickable(role = Role.Button, onClick = onEmergencyStop)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag("jarvis-estop-header"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(MikaIcons.Stop, JarvisUiCopy.ACTION_ESTOP, Modifier.size(14.dp), tint = c.bad)
                    Text(
                        JarvisUiCopy.ACTION_ESTOP,
                        style = MikaType.Caption.copy(fontWeight = FontWeight.SemiBold),
                        color = c.bad,
                        maxLines = 1,
                    )
                }
            }
        }

        // Progressive disclosure secondary strip: Active Bot, PhoneBot toggle, PiP Switcher, Pair, Local Mode
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (!sessionState.isLocalIsolatedMode && header.isClientEnabled) {
                val botLabel = header.activeBot?.let { "@${it.name}" }
                    ?: if (sessionState.bots.isNotEmpty()) "${JarvisUiCopy.ACTION_OPEN_DRAWER} (${sessionState.bots.size})"
                    else JarvisUiCopy.ACTION_OPEN_DRAWER
                HeaderActionChip(
                    icon = MikaIcons.Spark,
                    label = botLabel,
                    active = header.activeBot != null,
                    tag = "jarvis-bot-drawer-button",
                    onClick = onOpenBotDrawer,
                )
            }

            if (header.phoneBotState != PhoneBotBadgeState.Hidden) {
                val (pbLabel, pbActive, pbTargetEnabled) = when (header.phoneBotState) {
                    PhoneBotBadgeState.Active -> Triple(JarvisUiCopy.PHONEBOT_STATE_ACTIVE, true, false)
                    PhoneBotBadgeState.PausedByPhone -> Triple(JarvisUiCopy.PHONEBOT_STATE_PAUSED, false, true)
                    PhoneBotBadgeState.RevokedByDesktop -> Triple(JarvisUiCopy.PHONEBOT_STATE_REVOKED, false, true)
                    PhoneBotBadgeState.NeedsPermission -> Triple(JarvisUiCopy.PHONEBOT_STATE_NEEDS_PERM, false, true)
                    PhoneBotBadgeState.Hidden -> Triple("", false, false)
                }
                HeaderActionChip(
                    icon = MikaIcons.Shield,
                    label = pbLabel,
                    active = pbActive,
                    tag = "jarvis-phonebot-toggle",
                    onClick = { onTogglePhoneBot(pbTargetEnabled) },
                )
            }

            HeaderActionChip(
                icon = MikaIcons.Screens,
                label = JarvisUiCopy.ACTION_SCREEN_PIP,
                active = pipExpanded,
                tag = "jarvis-pip-toggle",
                onClick = onTogglePip,
            )

            HeaderActionChip(
                icon = MikaIcons.Link,
                label = if (header.isPaired) JarvisUiCopy.ACTION_PAIRED else JarvisUiCopy.ACTION_PAIR,
                active = header.isPaired && !sessionState.isLocalIsolatedMode,
                tag = "jarvis-pair-button",
                onClick = onOpenPairing,
            )

            HeaderActionChip(
                icon = MikaIcons.Phone,
                label = if (sessionState.isLocalIsolatedMode) {
                    JarvisUiCopy.ACTION_SWITCH_TO_DESKTOP
                } else {
                    JarvisUiCopy.ACTION_SWITCH_TO_LOCAL
                },
                active = sessionState.isLocalIsolatedMode,
                tag = "jarvis-local-mode-toggle",
                onClick = onToggleLocalMode,
            )
        }
    }
}

@Composable
private fun HeaderActionChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    val c = MikaTheme.colors
    val bg = if (active) c.accentSoft else c.fill
    val fg = if (active) c.accent else c.ink2
    Row(
        Modifier
            .heightIn(min = 30.dp)
            .clip(MikaShapes.Pill)
            .background(bg)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, null, Modifier.size(14.dp), tint = fg)
        Text(label, style = MikaType.Hint.copy(fontWeight = FontWeight.Medium), color = fg, maxLines = 1)
    }
}

/**
 * Pinned A2UI `FrontDesk` / `DeskNeed` approval bar placed ABOVE the scrollable timeline
 * so pending confirmations are never scrolled away. Reuses [NeedCard] + [CardButton].
 */
@Composable
internal fun JarvisPinnedApprovalBar(
    approvals: List<A2uiApprovalRequest>,
    resolvingApprovalId: String?,
    onResolve: (A2uiApprovalRequest, ApprovalDecision) -> Unit,
) {
    if (approvals.isEmpty()) return
    val c = MikaTheme.colors
    val nowMs by produceState(System.currentTimeMillis(), approvals.map { it.approvalId to it.expiresAt }) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1_000)
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = MikaSpace.Page)
            .testTag("jarvis-pinned-approval-bar"),
    ) {
        approvals.take(2).forEach { req ->
            val busy = resolvingApprovalId == req.approvalId
            val expiryText = JarvisUiStateMapper.formatApprovalExpiry(req.expiresAt, nowMs)
            val bodyText = buildString {
                if (req.summary.isNotBlank()) append(req.summary)
                if (req.workspaceRealPath.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append("Workspace: ").append(req.workspaceRealPath)
                }
            }.ifBlank { req.title }

            val footerLabel = buildList {
                if (req.botId.isNotBlank()) add("@${req.botId}")
                if (req.riskLevel.isNotBlank()) add("${JarvisUiCopy.APPROVAL_RISK_PREFIX}: ${req.riskLevel.uppercase()}")
                if (expiryText.isNotBlank()) add(expiryText)
            }.joinToString(" · ")

            Box(Modifier.testTag("jarvis-approval-${req.approvalId}")) {
                NeedCard(
                    title = req.title.ifBlank { "Approval Required" },
                    body = bodyText,
                    footer = footerLabel.takeIf { it.isNotBlank() }?.let { meta ->
                        {
                            Text(meta, style = MikaType.Hint, color = c.ink3, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    buttons = {
                        CardButton(
                            text = JarvisUiCopy.ACTION_DENY,
                            primary = false,
                            onClick = { if (!busy) onResolve(req, ApprovalDecision.Deny) },
                        )
                        CardButton(
                            text = if (busy) JarvisUiCopy.ACTION_APPROVING else JarvisUiCopy.ACTION_APPROVE,
                            primary = true,
                            onClick = { if (!busy) onResolve(req, ApprovalDecision.Approve) },
                        )
                    },
                )
            }
        }
        if (approvals.size > 2) {
            Text(
                "+${approvals.size - 2} more pending approvals",
                Modifier.padding(bottom = 6.dp),
                style = MikaType.Hint,
                color = c.warn,
            )
        }
    }
}

/**
 * Inline banners for Isolated Local Mode, `unknown_outcome` terminal honesty, 8s sleep warning,
 * and single local offline draft (never auto-replayed).
 */
@Composable
internal fun JarvisStatusBanners(
    sessionState: PersonalSessionState,
    isBotStudioEdition: Boolean,
    showUnknownOutcome: Boolean = JarvisUiStateMapper.shouldShowUnknownOutcomeBanner(sessionState),
    onSwitchToDesktop: () -> Unit,
    onRefresh: () -> Unit,
    onDismissError: () -> Unit,
    pairingConfig: PairingConfig = PairingConfig(),
    phoneControlReady: Boolean = true,
    onOpenPhonePermissions: () -> Unit = {},
) {
    val c = MikaTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = MikaSpace.Page),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (isBotStudioEdition && sessionState.isLocalIsolatedMode) {
            BannerCard(
                bg = c.accentSoft,
                fg = c.accent,
                text = JarvisUiCopy.BANNER_LOCAL_ISOLATED,
                actionLabel = JarvisUiCopy.ACTION_SWITCH_TO_DESKTOP,
                onAction = onSwitchToDesktop,
                tag = "jarvis-local-isolated-banner",
            )
        }
        if (JarvisUiStateMapper.shouldShowPhoneBotOnlyBanner(sessionState, pairingConfig)) {
            BannerCard(
                bg = c.accentSoft,
                fg = c.accent,
                text = JarvisUiCopy.BANNER_PHONEBOT_ONLY,
                actionLabel = null,
                onAction = {},
                tag = "jarvis-phonebot-only-banner",
            )
        }
        if (JarvisUiStateMapper.shouldShowPhoneBotPermissionsBanner(sessionState, pairingConfig, phoneControlReady)) {
            BannerCard(
                bg = c.warnSoft,
                fg = c.warn,
                text = JarvisUiCopy.BANNER_PHONEBOT_PERMISSIONS,
                actionLabel = JarvisUiCopy.PHONEBOT_SETUP_ACTION,
                onAction = onOpenPhonePermissions,
                tag = "jarvis-phonebot-permissions-banner",
            )
        }
        if (JarvisUiStateMapper.isSleepWarning(sessionState) && !sessionState.isLocalIsolatedMode) {
            BannerCard(
                bg = c.warnSoft,
                fg = c.warn,
                text = JarvisUiCopy.BANNER_SLEEP_WARNING,
                actionLabel = JarvisUiCopy.ACTION_RECONNECT,
                onAction = onRefresh,
                tag = "jarvis-sleep-banner",
            )
        }
        if (showUnknownOutcome) {
            BannerCard(
                bg = c.warnSoft,
                fg = c.warn,
                text = JarvisUiCopy.BANNER_UNKNOWN_OUTCOME,
                actionLabel = JarvisUiCopy.ACTION_DISMISS,
                onAction = onDismissError,
                tag = "jarvis-unknown-outcome-banner",
            )
        }
        if (JarvisUiStateMapper.shouldShowOfflineDraftBanner(sessionState)) {
            BannerCard(
                bg = c.neutralSoft,
                fg = c.ink2,
                text = JarvisUiCopy.BANNER_OFFLINE_DRAFT,
                actionLabel = null,
                onAction = {},
                tag = "jarvis-offline-draft-banner",
            )
        }
    }
}

@Composable
private fun BannerCard(
    bg: Color,
    fg: Color,
    text: String,
    actionLabel: String?,
    onAction: () -> Unit,
    tag: String,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(MikaShapes.Card)
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text, Modifier.weight(1f), style = MikaType.Caption, color = fg)
        if (actionLabel != null) {
            TextButton(onClick = onAction, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                Text(actionLabel, style = MikaType.Caption.copy(fontWeight = FontWeight.SemiBold), color = fg)
            }
        }
    }
}

/**
 * Header-togglable PiP Switcher: `[Desktop Virtual Screen | Phone Background Screen]`.
 * Subscribes to `botStudioPort.subscribeViewport(...)` only while Desktop Virtual Screen is active
 * and foreground-started, unsubscribing via [LifecycleStartEffect] on `ON_STOP`/collapse/switch/Local mode.
 * Never writes to `PersonalReplayStore`.
 */
@Composable
internal fun JarvisPipPanel(
    botStudioPort: BotStudioSessionPort?,
    sessionState: PersonalSessionState,
    phonePreview: Flow<PersonalPhonePreview?>,
    onOpenPhoneReplay: (PersonalPhonePreview) -> Unit,
    onClose: () -> Unit,
) {
    val c = MikaTheme.colors
    var selectedTab by rememberSaveable { mutableIntStateOf(if (sessionState.isLocalIsolatedMode) 1 else 0) }
    var expandDesktopDialog by remember { mutableStateOf(false) }
    val isDesktopMode = selectedTab == 0 && botStudioPort != null && !sessionState.isLocalIsolatedMode

    LifecycleStartEffect(isDesktopMode, botStudioPort, sessionState.activeBotId) {
        if (isDesktopMode) {
            botStudioPort.subscribeViewport(botId = sessionState.activeBotId, target = "desktop", ackMode = true)
        }
        onStopOrDispose {
            if (isDesktopMode) {
                botStudioPort.unsubscribeViewport()
            }
        }
    }

    val desktopBitmap by produceState<Bitmap?>(null, sessionState.desktopFrame) {
        val bytes = sessionState.desktopFrame
        value = if (bytes == null || bytes.isEmpty()) null else {
            withContext(Dispatchers.Default) {
                runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
            }
        }
    }
    val latestPhonePreview by phonePreview.collectAsState(initial = null)

    MikaCard(
        Modifier
            .padding(horizontal = MikaSpace.Page, vertical = 4.dp)
            .testTag("jarvis-pip-panel"),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.weight(1f)) {
                    SegmentedControl(
                        options = listOf(JarvisUiCopy.PIP_DESKTOP, JarvisUiCopy.PIP_PHONE),
                        selected = selectedTab,
                        onSelect = { selectedTab = it },
                        tags = listOf("pip-tab-desktop", "pip-tab-phone"),
                    )
                }
                BarIconButton(MikaIcons.Close, JarvisUiCopy.ACTION_CLOSE, onClose)
            }

            if (selectedTab == 0) {
                val bmp = desktopBitmap
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(150.dp)
                        .clip(MikaShapes.Tile)
                        .background(c.fill)
                        .then(if (bmp != null) Modifier.clickable(role = Role.Button) { expandDesktopDialog = true } else Modifier)
                        .testTag("jarvis-pip-desktop-frame"),
                    contentAlignment = Alignment.Center,
                ) {
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = JarvisUiCopy.PIP_DESKTOP,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                        )
                    } else {
                        Text(
                            if (botStudioPort == null || sessionState.isLocalIsolatedMode || !JarvisUiStateMapper.mapHeaderUi(sessionState, botStudioPort.pairingConfig.value).isOnline) {
                                JarvisUiCopy.PIP_DESKTOP_OFFLINE
                            } else {
                                JarvisUiCopy.PIP_DESKTOP_WAITING
                            },
                            style = MikaType.Caption,
                            color = c.ink2,
                        )
                    }
                }
            } else {
                val preview = latestPhonePreview
                val frame = preview?.frame?.takeUnless { it.isRecycled }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(150.dp)
                        .clip(MikaShapes.Tile)
                        .background(c.fill)
                        .then(if (preview != null && frame != null) Modifier.clickable(role = Role.Button) { onOpenPhoneReplay(preview) } else Modifier)
                        .testTag("jarvis-pip-phone-frame"),
                    contentAlignment = Alignment.Center,
                ) {
                    if (frame != null) {
                        Image(
                            bitmap = frame.asImageBitmap(),
                            contentDescription = JarvisUiCopy.PIP_PHONE,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                        )
                    } else {
                        Text(JarvisUiCopy.PIP_PHONE_EMPTY, style = MikaType.Caption, color = c.ink2)
                    }
                }
            }
        }
    }

    if (expandDesktopDialog) {
        val bmp = desktopBitmap
        if (bmp != null) {
            ActivitySizedDialog(onDismiss = { expandDesktopDialog = false }) { safeArea ->
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(c.bg)
                        .then(safeArea)
                        .padding(12.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(JarvisUiCopy.PIP_DESKTOP, style = MikaType.Title, color = c.ink)
                        BarIconButton(MikaIcons.Close, JarvisUiCopy.ACTION_CLOSE, onClick = { expandDesktopDialog = false })
                    }
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        ZoomableFrame(bmp, JarvisUiCopy.PIP_DESKTOP, Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
}

/**
 * Bottom active-task capsule reusing [DeskTray] styling + persistent global `P0` Emergency Stop bar.
 */
@Composable
internal fun JarvisTaskCapsule(
    tasks: List<DeskTaskView>,
    reduceMotion: Boolean,
    backdrop: GlassBackdrop?,
    onStopTask: (String) -> Unit,
    onTaskDetail: (String) -> Unit,
    onEmergencyStopAll: () -> Unit,
) {
    if (tasks.isEmpty()) return
    val c = MikaTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = MikaSpace.Page)
            .testTag("jarvis-task-capsule"),
    ) {
        DeskTray(
            tasks = tasks,
            reduceMotion = reduceMotion,
            backdrop = backdrop,
            onStop = onStopTask,
            onDetail = onTaskDetail,
        )
        Row(
            Modifier
                .fillMaxWidth()
                .padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            Row(
                Modifier
                    .clip(MikaShapes.Pill)
                    .background(c.badSoft)
                    .clickable(role = Role.Button, onClick = onEmergencyStopAll)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .testTag("jarvis-estop-capsule"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(MikaIcons.Stop, JarvisUiCopy.ACTION_ESTOP_ALL, Modifier.size(12.dp), tint = c.bad)
                Text(
                    JarvisUiCopy.ACTION_ESTOP_ALL,
                    style = MikaType.Micro.copy(fontWeight = FontWeight.SemiBold),
                    color = c.bad,
                )
            }
        }
    }
}

/**
 * Host-grouped 45-Bot Drawer (`ModalBottomSheet`) grouping Desktop ACP, Codex, Remote Node, and Phone bots
 * by `hostLabel` (`hostId`). Allows selecting the active Bot or inserting `@Bot` into the draft.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun JarvisBotDrawerSheet(
    bots: List<BotRosterEntry>,
    activeBotId: String?,
    onSelectBot: (String?) -> Unit,
    onMentionBot: (BotRosterEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = MikaTheme.colors
    var query by rememberSaveable { mutableStateOf("") }
    val groups = remember(bots, query) { BotMentionParser.groupBotsByHost(bots, query) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = c.surface,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .padding(horizontal = MikaSpace.S16)
                .testTag("jarvis-bot-drawer"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("${JarvisUiCopy.DRAWER_TITLE} (${bots.size})", style = MikaType.Title, color = c.ink)
                TextButton(onClick = { onSelectBot(null); onDismiss() }) {
                    Text(JarvisUiCopy.DRAWER_AUTO_BOT, style = MikaType.Caption)
                }
            }

            MikaTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = { Text(JarvisUiCopy.DRAWER_SEARCH_HINT) },
                leadingIcon = { Icon(MikaIcons.Search, null, Modifier.size(18.dp)) },
            )

            if (groups.isEmpty()) {
                Box(Modifier.fillMaxWidth().padding(vertical = 32.dp), contentAlignment = Alignment.Center) {
                    Text(JarvisUiCopy.DRAWER_EMPTY, style = MikaType.Body, color = c.ink2)
                }
            } else {
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f, fill = false),
                    contentPadding = PaddingValues(bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    groups.forEach { group ->
                        item(key = "host-${group.hostKey}") {
                            Text(
                                "${group.hostLabel} (${group.bots.size})",
                                Modifier.padding(top = 4.dp, start = 4.dp),
                                style = MikaType.Label,
                                color = c.ink2,
                            )
                        }
                        items(group.bots, key = { it.id }) { bot ->
                            BotRosterRow(
                                bot = bot,
                                selected = bot.id == activeBotId,
                                onSelect = {
                                    onSelectBot(bot.id)
                                    onDismiss()
                                },
                                onMention = {
                                    onMentionBot(bot)
                                    onDismiss()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BotRosterRow(
    bot: BotRosterEntry,
    selected: Boolean,
    onSelect: () -> Unit,
    onMention: () -> Unit,
) {
    val c = MikaTheme.colors
    val online = bot.status.equals("online", ignoreCase = true)
    Row(
        Modifier
            .fillMaxWidth()
            .cardSurface(c, MikaShapes.Card)
            .clip(MikaShapes.Card)
            .then(
                if (selected) Modifier.border(1.dp, c.accent, MikaShapes.Card)
                else Modifier,
            )
            .clickable(role = Role.Button, onClick = onSelect)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("jarvis-bot-row-${bot.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .size(9.dp)
                .background(if (online) c.ok else c.ink3, CircleShape),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    bot.name,
                    style = MikaType.BodyStrong,
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (bot.isPrimary) {
                    StatusPill(JarvisUiCopy.DRAWER_PRIMARY_BADGE, PillTone.Accent)
                }
                if (bot.isRemoteNode) {
                    StatusPill(JarvisUiCopy.DRAWER_NODE_BADGE, PillTone.Neutral)
                }
            }
            val sub = buildList {
                if (bot.kind.isNotBlank()) add(bot.kind)
                if (bot.capabilities.isNotEmpty()) add(bot.capabilities.joinToString(", "))
                if (!online && bot.status.isNotBlank()) add(bot.status)
            }.joinToString(" · ")
            if (sub.isNotBlank()) {
                Text(sub, style = MikaType.Caption, color = c.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(4.dp))
        TextButton(onClick = onMention, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
            Text(JarvisUiCopy.DRAWER_MENTION_BUTTON, style = MikaType.Caption.copy(fontWeight = FontWeight.SemiBold))
        }
    }
}
