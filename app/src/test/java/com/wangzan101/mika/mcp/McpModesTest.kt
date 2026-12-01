package com.wangzan101.mika.mcp

import com.wangzan101.mika.core.remote.RelayPairing
import com.wangzan101.mika.settings.AesGcmKeyCipher
import com.wangzan101.mika.settings.McpSettings
import com.wangzan101.mika.settings.McpUsbSettings
import com.wangzan101.mika.settings.RelaySettings
import javax.crypto.KeyGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpModesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val settingsDir get() = tmp.root.resolve("settings")
    private fun network() = McpSettings(settingsDir, AesGcmKeyCipher { key })
    private fun usb() = McpUsbSettings(settingsDir, { "boot-1" }, { tmp.root.resolve("usb-info.json") })
    private fun relay() = RelaySettings(settingsDir, AesGcmKeyCipher { key })

    @Test
    fun lanOnAndOffToggleNetworkWithoutAffectingUsbOrRelay() {
        val n = network()
        val u = usb()
        val r = relay().apply { save(RelayPairing("https://relay.example/", "d".repeat(43))) }

        assertEquals("com.wangzan101.mika.mcp.LAN_ON", McpModes.ACTION_LAN_ON)
        assertEquals("com.wangzan101.mika.mcp.LAN_OFF", McpModes.ACTION_LAN_OFF)

        McpModes.apply(McpModes.ACTION_LAN_ON, n, u, r)
        assertTrue(n.enabled.value)
        assertTrue(network().enabled.value)
        assertFalse(u.enabled.value)
        assertFalse(r.config.value.enabled)
        assertEquals(McpModes.Listen.PrivateNetworks, McpModes.listen(n.enabled.value, u.enabled.value))

        // Re-applying LAN_ON is idempotent and preserves the existing LAN token.
        val token = n.token()
        McpModes.apply(McpModes.ACTION_LAN_ON, n, u, r)
        assertTrue(n.enabled.value)
        assertEquals(token, n.token())

        // Enabling USB and Relay alongside LAN, then turning LAN off must keep USB and Relay untouched.
        McpModes.apply(McpModes.ACTION_USB_ON, n, u, r)
        r.setEnabled(true)
        assertEquals(McpModes.Listen.PrivateNetworks, McpModes.listen(n.enabled.value, u.enabled.value))

        McpModes.apply(McpModes.ACTION_LAN_OFF, n, u, r)
        assertFalse(n.enabled.value)
        assertFalse(network().enabled.value)
        assertTrue(u.enabled.value)
        assertTrue(r.config.value.enabled)
        assertEquals(McpModes.Listen.LoopbackOnly, McpModes.listen(n.enabled.value, u.enabled.value))

        // Turning USB off when LAN is already off brings local listening to Off while leaving Relay on.
        McpModes.apply(McpModes.ACTION_USB_OFF, n, u, r)
        assertFalse(u.enabled.value)
        assertTrue(r.config.value.enabled)
        assertEquals(McpModes.Listen.Off, McpModes.listen(n.enabled.value, u.enabled.value))
    }

    @Test
    fun turnOffAndUnknownActionsRemainFullyCompatible() {
        val n = network()
        val u = usb()
        val r = relay().apply { save(RelayPairing("https://relay.example/", "d".repeat(43))) }

        McpModes.apply(McpModes.ACTION_LAN_ON, n, u, r)
        McpModes.apply(McpModes.ACTION_USB_ON, n, u, r)
        r.setEnabled(true)

        // Null and unrecognized actions do not change any transport toggles.
        McpModes.apply(null, n, u, r)
        McpModes.apply("com.wangzan101.mika.mcp.UNKNOWN", n, u, r)
        assertTrue(n.enabled.value)
        assertTrue(u.enabled.value)
        assertTrue(r.config.value.enabled)

        // ACTION_TURN_OFF disables LAN, USB, and Relay together.
        McpModes.apply(McpModes.ACTION_TURN_OFF, n, u, r)
        assertFalse(n.enabled.value)
        assertFalse(u.enabled.value)
        assertFalse(r.config.value.enabled)
        assertEquals(McpModes.Listen.Off, McpModes.listen(n.enabled.value, u.enabled.value))
    }
}
