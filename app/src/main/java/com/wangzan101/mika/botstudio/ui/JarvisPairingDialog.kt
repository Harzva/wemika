package com.wangzan101.mika.botstudio.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.botstudio.BotStudioSessionPort
import com.wangzan101.mika.botstudio.PairingConfig
import com.wangzan101.mika.botstudio.PairingRole
import com.wangzan101.mika.botstudio.PairingStore
import com.wangzan101.mika.botstudio.PairingTarget
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.settings.AccessibilityState
import com.wangzan101.mika.settings.SystemStatus
import com.wangzan101.mika.ui.components.ActivitySizedDialog
import com.wangzan101.mika.ui.components.BarIconButton
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaCard
import com.wangzan101.mika.ui.components.MikaSwitch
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
import kotlinx.coroutines.launch

private data class PendingPairingConfirmation(
    val rawLinkOrOrigin: String,
    val target: PairingTarget,
    val manualToken: String? = null,
    val manualSpkiPin: String? = null,
)

/**
 * Dual-Mode Pairing dialog supporting:
 * - Paired host inspection (hostLabel, mode badge, independent live PhoneBot toggle, permission readiness) & Unpair
 * - Live QR Scan (`Camera2` + `zxing:core` + `PickVisualMedia`)
 * - Link Paste (`openbot://pair?...`, `openbot://connect?...`, `https://.../phone/#pair=...`)
 * - Manual LAN / Tailscale host + token + optional SPKI pin entry
 * - Two-step Mode Confirmation Sheet (`client` / `phonebot` / `dual` with monotonic downgrade and progressive
 *   permission checklist ONLY when PhoneBot is selected).
 * Zero Desktop API keys are ever requested or persisted.
 */
@Composable
internal fun JarvisPairingDialog(
    port: BotStudioSessionPort,
    pairingConfig: PairingConfig,
    initialRawLink: String?,
    onDismiss: () -> Unit,
    systemStatus: SystemStatus? = null,
    onOpenAccessibility: () -> Unit = {},
    onOpenPhoneSetup: () -> Unit = {},
) {
    val c = MikaTheme.colors
    val scope = rememberCoroutineScope()
    val defaultDeviceName = remember { Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android" }

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var rawLinkInput by rememberSaveable { mutableStateOf("") }
    var manualOrigin by rememberSaveable { mutableStateOf("") }
    var manualToken by rememberSaveable { mutableStateOf("") }
    var manualSpki by rememberSaveable { mutableStateOf("") }
    var deviceName by rememberSaveable { mutableStateOf(defaultDeviceName) }
    var pairingBusy by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var pendingConfirmation by remember { mutableStateOf<PendingPairingConfirmation?>(null) }
    var dualClientChecked by remember { mutableStateOf(true) }
    var dualPhoneBotChecked by remember { mutableStateOf(true) }
    var scannerResetKey by remember { mutableIntStateOf(0) }

    val a11yReady = systemStatus?.accessibility == AccessibilityState.On
    val shellReady = systemStatus?.builtinShell == BuiltinShellStatus.Running
    val phoneReady = JarvisUiStateMapper.isPhoneControlReady(systemStatus)

    fun stageConfirmation(
        rawLinkOrOrigin: String,
        manualTokenArg: String? = null,
        manualSpkiArg: String? = null,
    ) {
        val parsed = runCatching {
            PairingStore.parsePairingTarget(
                raw = rawLinkOrOrigin,
                fallbackToken = manualTokenArg,
                fallbackSpkiPin = manualSpkiArg,
            )
        }
        parsed.onSuccess { target ->
            dualClientChecked = target.role != PairingRole.PhoneBot
            dualPhoneBotChecked = target.role != PairingRole.Client
            pendingConfirmation = PendingPairingConfirmation(
                rawLinkOrOrigin = rawLinkOrOrigin,
                target = target,
                manualToken = manualTokenArg,
                manualSpkiPin = manualSpkiArg,
            )
            errorMessage = null
        }.onFailure { e ->
            errorMessage = e.message ?: "Invalid pairing link or parameters."
            scannerResetKey++
        }
    }

    LaunchedEffect(initialRawLink) {
        val raw = initialRawLink?.trim().orEmpty()
        if (raw.isEmpty()) return@LaunchedEffect
        when (val action = PairingLinkNormalizer.resolveForPairingState(raw, pairingConfig.paired)) {
            is PairingLinkAction.Pair -> {
                selectedTab = 1
                rawLinkInput = action.normalizedUri
                errorMessage = null
                runCatching { PairingStore.parsePairingTarget(action.normalizedUri) }.onSuccess { target ->
                    dualClientChecked = target.role != PairingRole.PhoneBot
                    dualPhoneBotChecked = target.role != PairingRole.Client
                    pendingConfirmation = PendingPairingConfirmation(
                        rawLinkOrOrigin = action.normalizedUri,
                        target = target,
                    )
                }
            }
            is PairingLinkAction.PrefillManual -> {
                selectedTab = 2
                manualOrigin = action.originHint
                errorMessage = null
            }
            is PairingLinkAction.ReconnectOnly -> {
                if (action.originHint != null) {
                    selectedTab = 2
                    manualOrigin = action.originHint
                }
            }
            null -> {
                selectedTab = 1
                rawLinkInput = raw
            }
        }
    }

    fun submitLink(raw: String) {
        if (pairingBusy) return
        val normalized = when (val action = PairingLinkNormalizer.parse(raw)) {
            is PairingLinkAction.Pair -> action.normalizedUri
            is PairingLinkAction.ReconnectOnly -> {
                if (pairingConfig.paired) {
                    port.refresh()
                    onDismiss()
                    return
                }
                errorMessage = "Enter a pairing token or scan a pairing QR code from Desktop."
                if (!action.originHint.isNullOrBlank()) {
                    manualOrigin = action.originHint
                    selectedTab = 2
                }
                scannerResetKey++
                return
            }
            is PairingLinkAction.PrefillManual -> {
                manualOrigin = action.originHint
                selectedTab = 2
                scannerResetKey++
                return
            }
            null -> raw.trim()
        }

        if (normalized.isBlank()) {
            errorMessage = "Paste an openbot://pair or #pair= link first."
            scannerResetKey++
            return
        }

        stageConfirmation(rawLinkOrOrigin = normalized)
    }

    fun submitManual() {
        if (pairingBusy) return
        val origin = manualOrigin.trim()
        val token = manualToken.trim()
        if (origin.isEmpty() || token.isEmpty()) {
            errorMessage = "Desktop origin and pairing token are required."
            return
        }
        stageConfirmation(
            rawLinkOrOrigin = origin,
            manualTokenArg = token,
            manualSpkiArg = manualSpki.trim().takeIf { it.isNotEmpty() },
        )
    }

    fun executePair(
        confirm: PendingPairingConfirmation,
        selectedRole: PairingRole,
        enablePhoneBot: Boolean,
    ) {
        if (pairingBusy) return
        pairingBusy = true
        errorMessage = null
        scope.launch {
            runCatching {
                port.pair(
                    rawLinkOrUrl = confirm.rawLinkOrOrigin,
                    deviceName = deviceName,
                    manualToken = confirm.manualToken,
                    manualSpkiPin = confirm.manualSpkiPin,
                    selectedRole = selectedRole,
                    enablePhoneBot = enablePhoneBot,
                )
            }.onSuccess {
                pairingBusy = false
                pendingConfirmation = null
                onDismiss()
            }.onFailure { e ->
                pairingBusy = false
                errorMessage = e.message ?: "Pairing failed"
            }
        }
    }

    val shape = RoundedCornerShape(24.dp)
    ActivitySizedDialog(onDismiss, dismissOnClickOutside = !pairingBusy) { safeArea ->
        Box(
            Modifier.fillMaxSize().then(safeArea).padding(MikaSpace.S12),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .widthIn(max = 460.dp)
                    .fillMaxWidth()
                    .cardSurface(c, shape)
                    .clip(shape)
                    .testTag("jarvis-pairing-dialog")
                    .verticalScroll(rememberScrollState())
                    .padding(MikaSpace.S16),
                verticalArrangement = Arrangement.spacedBy(MikaSpace.S12),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        if (pendingConfirmation != null) JarvisUiCopy.PAIRING_CONFIRM_TITLE else JarvisUiCopy.PAIRING_TITLE,
                        style = MikaType.Title,
                        color = c.ink,
                    )
                    BarIconButton(MikaIcons.Close, JarvisUiCopy.ACTION_CLOSE, onClick = { if (!pairingBusy) onDismiss() })
                }

                val currentConfirmation = pendingConfirmation
                if (currentConfirmation != null) {
                    PairingConfirmationCard(
                        confirmation = currentConfirmation,
                        deviceName = deviceName,
                        onDeviceNameChange = { deviceName = it },
                        dualClientChecked = dualClientChecked,
                        dualPhoneBotChecked = dualPhoneBotChecked,
                        onDualClientChange = { checked ->
                            if (checked || dualPhoneBotChecked) {
                                dualClientChecked = checked
                            }
                        },
                        onDualPhoneBotChange = { checked ->
                            if (checked || dualClientChecked) {
                                dualPhoneBotChecked = checked
                            }
                        },
                        a11yReady = a11yReady,
                        shellReady = shellReady,
                        phoneReady = phoneReady,
                        busy = pairingBusy,
                        onOpenAccessibility = onOpenAccessibility,
                        onOpenPhoneSetup = onOpenPhoneSetup,
                        onConfirm = { role, enablePhoneBot ->
                            executePair(currentConfirmation, role, enablePhoneBot)
                        },
                        onBack = {
                            if (!pairingBusy) {
                                pendingConfirmation = null
                                errorMessage = null
                                scannerResetKey++
                            }
                        },
                    )
                } else {
                    if (pairingConfig.paired) {
                        PairedHostCard(
                            pairingConfig = pairingConfig,
                            a11yReady = a11yReady,
                            shellReady = shellReady,
                            phoneReady = phoneReady,
                            busy = pairingBusy,
                            onTogglePhoneBot = { enable ->
                                port.setPhoneBotEnabled(enable)
                            },
                            onOpenAccessibility = onOpenAccessibility,
                            onOpenPhoneSetup = onOpenPhoneSetup,
                            onReconnect = { port.refresh(); onDismiss() },
                            onUnpair = {
                                port.unpair()
                                errorMessage = null
                            },
                        )
                        HorizontalDivider(color = c.hair)
                    }

                    SegmentedControl(
                        options = listOf(
                            JarvisUiCopy.PAIRING_TAB_QR,
                            JarvisUiCopy.PAIRING_TAB_LINK,
                            JarvisUiCopy.PAIRING_TAB_MANUAL,
                        ),
                        selected = selectedTab,
                        onSelect = {
                            selectedTab = it
                            errorMessage = null
                        },
                        tags = listOf("pair-tab-qr", "pair-tab-link", "pair-tab-manual"),
                    )

                    MikaTextField(
                        value = deviceName,
                        onValueChange = { deviceName = it },
                        enabled = !pairingBusy,
                        singleLine = true,
                        label = { Text(JarvisUiCopy.PAIRING_DEVICE_LABEL) },
                    )

                    when (selectedTab) {
                        0 -> {
                            JarvisQrScannerSection(
                                onQrDecoded = { decoded -> submitLink(decoded) },
                                onError = { msg -> errorMessage = msg },
                                resetKey = scannerResetKey,
                            )
                        }
                        1 -> {
                            MikaTextField(
                                value = rawLinkInput,
                                onValueChange = { rawLinkInput = it },
                                enabled = !pairingBusy,
                                label = { Text(JarvisUiCopy.PAIRING_LINK_LABEL) },
                                placeholder = { Text(JarvisUiCopy.PAIRING_LINK_PLACEHOLDER, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                maxLines = 3,
                                modifier = Modifier.testTag("pair-link-input"),
                            )
                            MikaButton(
                                text = JarvisUiCopy.ACTION_CONNECT,
                                onClick = { submitLink(rawLinkInput) },
                                modifier = Modifier.fillMaxWidth().testTag("pair-link-submit"),
                                enabled = !pairingBusy && rawLinkInput.isNotBlank(),
                            )
                        }
                        else -> {
                            MikaTextField(
                                value = manualOrigin,
                                onValueChange = { manualOrigin = it },
                                enabled = !pairingBusy,
                                singleLine = true,
                                label = { Text(JarvisUiCopy.PAIRING_ORIGIN_LABEL) },
                                placeholder = { Text(JarvisUiCopy.PAIRING_ORIGIN_PLACEHOLDER, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.testTag("pair-manual-origin"),
                            )
                            MikaTextField(
                                value = manualToken,
                                onValueChange = { manualToken = it },
                                enabled = !pairingBusy,
                                singleLine = true,
                                label = { Text(JarvisUiCopy.PAIRING_TOKEN_LABEL) },
                                placeholder = { Text(JarvisUiCopy.PAIRING_TOKEN_PLACEHOLDER) },
                                modifier = Modifier.testTag("pair-manual-token"),
                            )
                            MikaTextField(
                                value = manualSpki,
                                onValueChange = { manualSpki = it },
                                enabled = !pairingBusy,
                                singleLine = true,
                                label = { Text(JarvisUiCopy.PAIRING_SPKI_LABEL) },
                                placeholder = { Text(JarvisUiCopy.PAIRING_SPKI_PLACEHOLDER) },
                                modifier = Modifier.testTag("pair-manual-spki"),
                            )
                            MikaButton(
                                text = JarvisUiCopy.ACTION_CONNECT,
                                onClick = ::submitManual,
                                modifier = Modifier.fillMaxWidth().testTag("pair-manual-submit"),
                                enabled = !pairingBusy && manualOrigin.isNotBlank() && manualToken.isNotBlank(),
                            )
                        }
                    }
                }

                if (pairingBusy) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.dp)
                    }
                }

                errorMessage?.let { err ->
                    Text(err, style = MikaType.Caption, color = c.bad)
                }

                Text(
                    JarvisUiCopy.PAIRING_ZERO_KEYS_NOTE,
                    style = MikaType.Micro,
                    color = c.ink3,
                )
            }
        }
    }
}

@Composable
private fun PairedHostCard(
    pairingConfig: PairingConfig,
    a11yReady: Boolean,
    shellReady: Boolean,
    phoneReady: Boolean,
    busy: Boolean,
    onTogglePhoneBot: (Boolean) -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenPhoneSetup: () -> Unit,
    onReconnect: () -> Unit,
    onUnpair: () -> Unit,
) {
    val c = MikaTheme.colors
    val transport = PairingLinkNormalizer.classifyOrigin(pairingConfig.origin, pairingConfig.hostLabel)
    val modeLabel = roleDisplayTitle(pairingConfig.role)
    val modeTone = when (pairingConfig.role) {
        PairingRole.Client -> PillTone.Neutral
        PairingRole.PhoneBot -> PillTone.Accent
        PairingRole.Dual -> PillTone.Ok
    }

    MikaCard {
        Column(
            Modifier.padding(MikaSpace.S12),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    pairingConfig.hostLabel.ifBlank { pairingConfig.origin },
                    style = MikaType.BodyStrong,
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusPill(
                        text = modeLabel,
                        tone = modeTone,
                        modifier = Modifier.testTag("pair-host-mode-pill"),
                    )
                    StatusPill(
                        text = when (transport) {
                            NetworkTransport.Tailscale -> JarvisUiCopy.TRANSPORT_TAILSCALE
                            NetworkTransport.Lan -> JarvisUiCopy.TRANSPORT_LAN
                            NetworkTransport.Unknown -> JarvisUiCopy.ACTION_PAIRED
                        },
                        tone = PillTone.Ok,
                    )
                }
            }
            Text(
                "Device: ${pairingConfig.deviceId} · Epoch ${pairingConfig.sessionEpoch}",
                style = MikaType.Caption,
                color = c.ink2,
            )
            if (pairingConfig.capabilities.isNotEmpty()) {
                Text(
                    pairingConfig.capabilities.joinToString(" · "),
                    style = MikaType.Micro,
                    color = c.ink3,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (pairingConfig.role != PairingRole.Client) {
                HorizontalDivider(color = c.hair)
                val phoneBotBadgeText = when {
                    !pairingConfig.desktopPhoneBotAllowed -> JarvisUiCopy.PHONEBOT_STATE_REVOKED
                    !pairingConfig.phoneBotEnabled -> JarvisUiCopy.PHONEBOT_STATE_PAUSED
                    !phoneReady -> JarvisUiCopy.PHONEBOT_STATE_NEEDS_PERM
                    else -> JarvisUiCopy.PHONEBOT_STATE_ACTIVE
                }
                val phoneBotTone = when {
                    !pairingConfig.desktopPhoneBotAllowed -> PillTone.Warn
                    !pairingConfig.phoneBotEnabled -> PillTone.Neutral
                    !phoneReady -> PillTone.Warn
                    else -> PillTone.Ok
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(JarvisUiCopy.PHONEBOT_TOGGLE_TITLE, style = MikaType.BodyStrong, color = c.ink)
                            StatusPill(phoneBotBadgeText, phoneBotTone)
                        }
                        Text(
                            if (!pairingConfig.desktopPhoneBotAllowed) {
                                JarvisUiCopy.PHONEBOT_REVOKED_HINT
                            } else {
                                JarvisUiCopy.PHONEBOT_TOGGLE_DESC
                            },
                            style = MikaType.Micro,
                            color = if (!pairingConfig.desktopPhoneBotAllowed) c.warn else c.ink2,
                        )
                    }
                    MikaSwitch(
                        checked = pairingConfig.phoneBotEnabled && pairingConfig.desktopPhoneBotAllowed,
                        onCheckedChange = { onTogglePhoneBot(it) },
                        enabled = !busy && pairingConfig.desktopPhoneBotAllowed,
                        modifier = Modifier.testTag("pair-phonebot-toggle"),
                    )
                }

                PhonePermissionChecklist(
                    a11yReady = a11yReady,
                    shellReady = shellReady,
                    onOpenAccessibility = onOpenAccessibility,
                    onOpenPhoneSetup = onOpenPhoneSetup,
                    tag = "pair-host-permission-checklist",
                )
            }

            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MikaButton(
                    text = JarvisUiCopy.ACTION_RECONNECT,
                    onClick = onReconnect,
                    modifier = Modifier.weight(1f),
                    kind = ButtonKind.Tonal,
                    size = ButtonSize.Small,
                    enabled = !busy,
                )
                TextButton(
                    onClick = onUnpair,
                    enabled = !busy,
                ) {
                    Text(JarvisUiCopy.ACTION_UNPAIR, color = c.bad)
                }
            }
        }
    }
}

@Composable
private fun PairingConfirmationCard(
    confirmation: PendingPairingConfirmation,
    deviceName: String,
    onDeviceNameChange: (String) -> Unit,
    dualClientChecked: Boolean,
    dualPhoneBotChecked: Boolean,
    onDualClientChange: (Boolean) -> Unit,
    onDualPhoneBotChange: (Boolean) -> Unit,
    a11yReady: Boolean,
    shellReady: Boolean,
    phoneReady: Boolean,
    busy: Boolean,
    onOpenAccessibility: () -> Unit,
    onOpenPhoneSetup: () -> Unit,
    onConfirm: (selectedRole: PairingRole, enablePhoneBot: Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val c = MikaTheme.colors
    val target = confirmation.target
    val transport = PairingLinkNormalizer.classifyOrigin(target.origin, target.host)
    val selectedRole = when (target.role) {
        PairingRole.Client -> PairingRole.Client
        PairingRole.PhoneBot -> PairingRole.PhoneBot
        PairingRole.Dual -> JarvisUiStateMapper.resolveDualModeSelection(
            clientChecked = dualClientChecked,
            phoneBotChecked = dualPhoneBotChecked,
        ) ?: PairingRole.Client
    }
    val showPermissions = JarvisUiStateMapper.shouldShowPermissionChecklist(selectedRole)

    Column(
        Modifier
            .fillMaxWidth()
            .testTag("pair-confirm-sheet"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MikaCard {
            Column(
                Modifier.padding(MikaSpace.S12),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        target.host.ifBlank { target.origin },
                        style = MikaType.BodyStrong,
                        color = c.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatusPill(
                            text = roleDisplayTitle(selectedRole),
                            tone = when (selectedRole) {
                                PairingRole.Client -> PillTone.Neutral
                                PairingRole.PhoneBot -> PillTone.Accent
                                PairingRole.Dual -> PillTone.Ok
                            },
                            modifier = Modifier.testTag("pair-confirm-mode-pill"),
                        )
                        if (transport != NetworkTransport.Unknown) {
                            StatusPill(
                                text = if (transport == NetworkTransport.Tailscale) {
                                    JarvisUiCopy.TRANSPORT_TAILSCALE
                                } else {
                                    JarvisUiCopy.TRANSPORT_LAN
                                },
                                tone = PillTone.Ok,
                            )
                        }
                    }
                }
                Text(
                    roleDisplayDescription(target.role),
                    style = MikaType.Caption,
                    color = c.ink2,
                )

                if (target.role == PairingRole.Dual) {
                    HorizontalDivider(color = c.hair, modifier = Modifier.padding(vertical = 4.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(JarvisUiCopy.PAIRING_DUAL_CLIENT_TOGGLE, style = MikaType.BodyStrong, color = c.ink)
                            Text(JarvisUiCopy.PAIRING_DUAL_CLIENT_HINT, style = MikaType.Micro, color = c.ink2)
                        }
                        MikaSwitch(
                            checked = dualClientChecked,
                            onCheckedChange = onDualClientChange,
                            enabled = !busy && (!dualClientChecked || dualPhoneBotChecked),
                            modifier = Modifier.testTag("pair-dual-client-toggle"),
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(JarvisUiCopy.PAIRING_DUAL_PHONEBOT_TOGGLE, style = MikaType.BodyStrong, color = c.ink)
                            Text(JarvisUiCopy.PAIRING_DUAL_PHONEBOT_HINT, style = MikaType.Micro, color = c.ink2)
                        }
                        MikaSwitch(
                            checked = dualPhoneBotChecked,
                            onCheckedChange = onDualPhoneBotChange,
                            enabled = !busy && (!dualPhoneBotChecked || dualClientChecked),
                            modifier = Modifier.testTag("pair-dual-phonebot-toggle"),
                        )
                    }
                    if (selectedRole == PairingRole.Client) {
                        Text(JarvisUiCopy.PAIRING_DOWNGRADE_CLIENT_NOTE, style = MikaType.Micro, color = c.ink2)
                    } else if (selectedRole == PairingRole.PhoneBot) {
                        Text(JarvisUiCopy.PAIRING_DOWNGRADE_PHONEBOT_NOTE, style = MikaType.Micro, color = c.warn)
                    }
                }
            }
        }

        MikaTextField(
            value = deviceName,
            onValueChange = onDeviceNameChange,
            enabled = !busy,
            singleLine = true,
            label = { Text(JarvisUiCopy.PAIRING_DEVICE_LABEL) },
        )

        if (showPermissions) {
            PhonePermissionChecklist(
                a11yReady = a11yReady,
                shellReady = shellReady,
                onOpenAccessibility = onOpenAccessibility,
                onOpenPhoneSetup = onOpenPhoneSetup,
                tag = "pair-permission-checklist",
            )
            if (!phoneReady) {
                Text(JarvisUiCopy.PERM_DEFERRED_HINT, style = MikaType.Micro, color = c.ink2)
            }
        }

        if (selectedRole == PairingRole.Client) {
            MikaButton(
                text = JarvisUiCopy.PAIRING_CONFIRM_BUTTON,
                onClick = { onConfirm(PairingRole.Client, false) },
                modifier = Modifier.fillMaxWidth().testTag("pair-confirm-submit"),
                kind = ButtonKind.Primary,
                size = ButtonSize.Medium,
                enabled = !busy,
            )
        } else if (phoneReady) {
            MikaButton(
                text = JarvisUiCopy.PAIRING_CONFIRM_BUTTON,
                onClick = { onConfirm(selectedRole, true) },
                modifier = Modifier.fillMaxWidth().testTag("pair-confirm-submit"),
                kind = ButtonKind.Primary,
                size = ButtonSize.Medium,
                enabled = !busy,
            )
        } else {
            MikaButton(
                text = JarvisUiCopy.PAIRING_CONFIRM_LATER_BUTTON,
                onClick = { onConfirm(selectedRole, false) },
                modifier = Modifier.fillMaxWidth().testTag("pair-confirm-later"),
                kind = ButtonKind.Primary,
                size = ButtonSize.Medium,
                enabled = !busy,
            )
        }

        MikaButton(
            text = JarvisUiCopy.PAIRING_CONFIRM_BACK,
            onClick = onBack,
            modifier = Modifier.fillMaxWidth().testTag("pair-confirm-back"),
            kind = ButtonKind.Tonal,
            size = ButtonSize.Small,
            enabled = !busy,
        )
    }
}

@Composable
private fun PhonePermissionChecklist(
    a11yReady: Boolean,
    shellReady: Boolean,
    onOpenAccessibility: () -> Unit,
    onOpenPhoneSetup: () -> Unit,
    tag: String,
) {
    val c = MikaTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .clip(MikaShapes.Tile)
            .background(c.fill)
            .border(0.5.dp, c.edge, MikaShapes.Tile)
            .padding(10.dp)
            .testTag(tag),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(JarvisUiCopy.PERM_SECTION_TITLE, style = MikaType.Caption, color = c.ink)
        PermissionChecklistRow(
            label = JarvisUiCopy.PERM_A11Y_LABEL,
            ready = a11yReady,
            actionLabel = JarvisUiCopy.PERM_ACTION_A11Y,
            onAction = onOpenAccessibility,
            rowTag = "pair-perm-a11y",
        )
        PermissionChecklistRow(
            label = JarvisUiCopy.PERM_SHELL_LABEL,
            ready = shellReady,
            actionLabel = JarvisUiCopy.PERM_ACTION_SHELL,
            onAction = onOpenPhoneSetup,
            rowTag = "pair-perm-shell",
        )
    }
}

@Composable
private fun PermissionChecklistRow(
    label: String,
    ready: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
    rowTag: String,
) {
    val c = MikaTheme.colors
    Row(
        Modifier.fillMaxWidth().testTag(rowTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MikaType.Caption, color = c.ink)
            StatusPill(
                text = if (ready) JarvisUiCopy.PERM_STATUS_READY else JarvisUiCopy.PERM_STATUS_REQUIRED,
                tone = if (ready) PillTone.Ok else PillTone.Warn,
            )
        }
        if (!ready) {
            MikaButton(
                text = actionLabel,
                onClick = onAction,
                kind = ButtonKind.Secondary,
                size = ButtonSize.Small,
            )
        }
    }
}

private fun roleDisplayTitle(role: PairingRole): String = when (role) {
    PairingRole.Client -> JarvisUiCopy.ROLE_CLIENT_TITLE
    PairingRole.PhoneBot -> JarvisUiCopy.ROLE_PHONEBOT_TITLE
    PairingRole.Dual -> JarvisUiCopy.ROLE_DUAL_TITLE
}

private fun roleDisplayDescription(role: PairingRole): String = when (role) {
    PairingRole.Client -> JarvisUiCopy.ROLE_CLIENT_DESC
    PairingRole.PhoneBot -> JarvisUiCopy.ROLE_PHONEBOT_DESC
    PairingRole.Dual -> JarvisUiCopy.ROLE_DUAL_DESC
}
