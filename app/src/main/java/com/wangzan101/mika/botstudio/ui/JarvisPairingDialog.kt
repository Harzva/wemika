package com.wangzan101.mika.botstudio.ui

import android.os.Build
import androidx.compose.foundation.background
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
import com.wangzan101.mika.ui.components.ActivitySizedDialog
import com.wangzan101.mika.ui.components.BarIconButton
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaCard
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.components.PillTone
import com.wangzan101.mika.ui.components.SegmentedControl
import com.wangzan101.mika.ui.components.StatusPill
import com.wangzan101.mika.ui.components.cardSurface
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaSpace
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.launch

/**
 * Pairing dialog supporting:
 * - Paired host inspection (hostLabel, deviceId, sessionEpoch, capabilities) & Unpair
 * - Live QR Scan (`Camera2` + `zxing:core` + `PickVisualMedia`)
 * - Link Paste (`openbot://pair?...`, `openbot://connect?...`, `https://.../phone/#pair=...`)
 * - Manual LAN / Tailscale host + token + optional SPKI pin entry
 * Zero Desktop API keys are ever requested or persisted.
 */
@Composable
internal fun JarvisPairingDialog(
    port: BotStudioSessionPort,
    pairingConfig: PairingConfig,
    initialRawLink: String?,
    onDismiss: () -> Unit,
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

    LaunchedEffect(initialRawLink) {
        val raw = initialRawLink?.trim().orEmpty()
        if (raw.isEmpty()) return@LaunchedEffect
        when (val action = PairingLinkNormalizer.resolveForPairingState(raw, pairingConfig.paired)) {
            is PairingLinkAction.Pair -> {
                selectedTab = 1
                rawLinkInput = action.normalizedUri
                errorMessage = null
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
                return
            }
            is PairingLinkAction.PrefillManual -> {
                manualOrigin = action.originHint
                selectedTab = 2
                return
            }
            null -> raw.trim()
        }

        if (normalized.isBlank()) {
            errorMessage = "Paste an openbot://pair or #pair= link first."
            return
        }

        pairingBusy = true
        errorMessage = null
        scope.launch {
            runCatching {
                port.pair(
                    rawLinkOrUrl = normalized,
                    deviceName = deviceName,
                )
            }.onSuccess {
                pairingBusy = false
                onDismiss()
            }.onFailure { e ->
                pairingBusy = false
                errorMessage = e.message ?: "Pairing failed"
            }
        }
    }

    fun submitManual() {
        if (pairingBusy) return
        val origin = manualOrigin.trim()
        val token = manualToken.trim()
        if (origin.isEmpty() || token.isEmpty()) {
            errorMessage = "Desktop origin and pairing token are required."
            return
        }
        pairingBusy = true
        errorMessage = null
        scope.launch {
            runCatching {
                port.pair(
                    rawLinkOrUrl = origin,
                    deviceName = deviceName,
                    manualToken = token,
                    manualSpkiPin = manualSpki.trim().takeIf { it.isNotEmpty() },
                )
            }.onSuccess {
                pairingBusy = false
                onDismiss()
            }.onFailure { e ->
                pairingBusy = false
                errorMessage = e.message ?: "Manual pairing failed"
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
                    Text(JarvisUiCopy.PAIRING_TITLE, style = MikaType.Title, color = c.ink)
                    BarIconButton(MikaIcons.Close, JarvisUiCopy.ACTION_CLOSE, onClick = { if (!pairingBusy) onDismiss() })
                }

                if (pairingConfig.paired) {
                    val transport = PairingLinkNormalizer.classifyOrigin(pairingConfig.origin, pairingConfig.hostLabel)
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
                                    pairingConfig.hostLabel.ifBlank { pairingConfig.origin },
                                    style = MikaType.BodyStrong,
                                    color = c.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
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
                            Row(
                                Modifier.fillMaxWidth().padding(top = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                MikaButton(
                                    text = JarvisUiCopy.ACTION_RECONNECT,
                                    onClick = { port.refresh(); onDismiss() },
                                    modifier = Modifier.weight(1f),
                                    kind = ButtonKind.Tonal,
                                    size = ButtonSize.Small,
                                    enabled = !pairingBusy,
                                )
                                TextButton(
                                    onClick = {
                                        port.unpair()
                                        errorMessage = null
                                    },
                                    enabled = !pairingBusy,
                                ) {
                                    Text(JarvisUiCopy.ACTION_UNPAIR, color = c.bad)
                                }
                            }
                        }
                    }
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
