package com.wangzan101.mika.botstudio

import com.wangzan101.mika.botstudio.ui.NetworkTransport
import com.wangzan101.mika.botstudio.ui.PairingLinkAction
import com.wangzan101.mika.botstudio.ui.PairingLinkNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingLinkNormalizerTest {

    private val validToken = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijk012345"

    @Test fun normalizesOpenbotConnectWithTokenToPairAndAcceptsInPairingStore() {
        val raw = "openbot://connect?url=https%3A%2F%2F100.88.12.5%3A3847&token=$validToken&spki=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA%3D"
        val action = PairingLinkNormalizer.parse(raw)
        assertTrue(action is PairingLinkAction.Pair)
        val pair = action as PairingLinkAction.Pair
        assertTrue(pair.normalizedUri.startsWith("openbot://pair?"))
        val parsed = PairingStore.parsePairingTarget(pair.normalizedUri)
        assertEquals("https://100.88.12.5:3847", parsed.origin)
        assertEquals(validToken, parsed.token)
        assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", parsed.spkiPin)
    }

    @Test fun openbotConnectWithoutTokenResolvesToReconnectWhenPairedOrManualWhenUnpaired() {
        val raw = "openbot://connect?url=https%3A%2F%2F192.168.1.50%3A3847"
        val pairedAction = PairingLinkNormalizer.resolveForPairingState(raw, isPaired = true)
        assertEquals(PairingLinkAction.ReconnectOnly(raw, "https://192.168.1.50:3847"), pairedAction)

        val unpairedAction = PairingLinkNormalizer.resolveForPairingState(raw, isPaired = false)
        assertEquals(PairingLinkAction.PrefillManual("https://192.168.1.50:3847"), unpairedAction)

        val bareAction = PairingLinkNormalizer.resolveForPairingState("openbot://connect", isPaired = false)
        assertEquals(PairingLinkAction.ReconnectOnly("openbot://connect", null), bareAction)
    }

    @Test fun acceptsOpenbotPairAndHttpsHashPairLinks() {
        val pairLink = "openbot://pair?url=https%3A%2F%2F192.168.1.10%3A3847&token=$validToken"
        assertEquals(
            PairingLinkAction.Pair(pairLink, "https://192.168.1.10:3847"),
            PairingLinkNormalizer.parse(pairLink),
        )

        val webLink = "https://desktop.tail1234.ts.net:3847/phone/#pair=$validToken&spki=BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="
        val webAction = PairingLinkNormalizer.parse(webLink) as PairingLinkAction.Pair
        assertEquals("https://desktop.tail1234.ts.net:3847", webAction.originHint)
        assertEquals("https://desktop.tail1234.ts.net:3847", PairingStore.parsePairingTarget(webAction.normalizedUri).origin)

        val pairWithHashFragment = "openbot://pair?url=https%3A%2F%2F192.168.1.10%3A3847#pair=$validToken&spki=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQ%3D"
        val hashPairAction = PairingLinkNormalizer.parse(pairWithHashFragment) as PairingLinkAction.Pair
        assertTrue(hashPairAction.normalizedUri.startsWith("openbot://pair?"))
        assertTrue(hashPairAction.normalizedUri.contains("token=$validToken"))
        val parsedTarget = PairingStore.parsePairingTarget(hashPairAction.normalizedUri)
        assertEquals("https://192.168.1.10:3847", parsedTarget.origin)
        assertEquals(validToken, parsedTarget.token)
        assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQ=", parsedTarget.spkiPin)

        // F8: openbot://pair?origin=...&token=... and host=...&token=... normalize origin/host to url= for PairingStore
        val originPairLink = "openbot://pair?origin=https%3A%2F%2F100.64.0.1%3A42327&token=$validToken"
        val originPairAction = PairingLinkNormalizer.parse(originPairLink) as PairingLinkAction.Pair
        assertEquals("https://100.64.0.1:42327", originPairAction.originHint)
        val parsedOriginTarget = PairingStore.parsePairingTarget(originPairAction.normalizedUri)
        assertEquals("https://100.64.0.1:42327", parsedOriginTarget.origin)
        assertEquals(validToken, parsedOriginTarget.token)

        val hostPairLink = "openbot://pair?host=https%3A%2F%2F192.168.1.88%3A3847&token=$validToken"
        val hostPairAction = PairingLinkNormalizer.parse(hostPairLink) as PairingLinkAction.Pair
        assertEquals("https://192.168.1.88:3847", PairingStore.parsePairingTarget(hostPairAction.normalizedUri).origin)
    }

    @Test fun rejectsUnsupportedLinks() {
        assertNull(PairingLinkNormalizer.parse("https://example.com/hello"))
        assertNull(PairingLinkNormalizer.parse("openbot://unknown?foo=bar"))
        assertNull(PairingLinkNormalizer.parse("   "))
    }

    @Test fun classifiesLanVsTailscaleOriginsAccurately() {
        assertEquals(NetworkTransport.Tailscale, PairingLinkNormalizer.classifyOrigin("https://100.64.0.1:3847"))
        assertEquals(NetworkTransport.Tailscale, PairingLinkNormalizer.classifyOrigin("https://100.127.255.254:3847"))
        assertEquals(NetworkTransport.Tailscale, PairingLinkNormalizer.classifyOrigin("https://studio.tail5a3.ts.net:3847"))
        assertEquals(NetworkTransport.Lan, PairingLinkNormalizer.classifyOrigin("https://192.168.1.25:3847"))
        assertEquals(NetworkTransport.Lan, PairingLinkNormalizer.classifyOrigin("https://10.0.0.12:3847"))
        assertEquals(NetworkTransport.Lan, PairingLinkNormalizer.classifyOrigin("https://172.16.4.8:3847"))
        assertEquals(NetworkTransport.Unknown, PairingLinkNormalizer.classifyOrigin("https://100.128.0.1:3847"))
    }

    @Test fun preservesRoleAcrossConnectPairFragmentAndHttpsLinks() {
        val connectPhoneBot = "openbot://connect?url=https%3A%2F%2F100.88.12.5%3A3847&token=$validToken&role=phonebot"
        val connectAction = PairingLinkNormalizer.parse(connectPhoneBot) as PairingLinkAction.Pair
        assertEquals("phonebot", connectAction.roleHint)
        assertTrue(connectAction.normalizedUri.contains("role=phonebot"))
        assertEquals(PairingRole.PhoneBot, PairingStore.parsePairingTarget(connectAction.normalizedUri).role)

        val pairDual = "openbot://pair?url=https%3A%2F%2F192.168.1.10%3A3847&token=$validToken&role=dual"
        val pairDualAction = PairingLinkNormalizer.parse(pairDual) as PairingLinkAction.Pair
        assertEquals("dual", pairDualAction.roleHint)
        assertEquals(PairingRole.Dual, PairingStore.parsePairingTarget(pairDualAction.normalizedUri).role)

        val pairFragRole = "openbot://pair?url=https%3A%2F%2F192.168.1.10%3A3847#pair=$validToken&role=phonebot"
        val pairFragAction = PairingLinkNormalizer.parse(pairFragRole) as PairingLinkAction.Pair
        assertEquals("phonebot", pairFragAction.roleHint)
        assertTrue(pairFragAction.normalizedUri.contains("role=phonebot"))
        assertEquals(PairingRole.PhoneBot, PairingStore.parsePairingTarget(pairFragAction.normalizedUri).role)

        val httpsDual = "https://desktop.tail1234.ts.net:3847/phone/#pair=$validToken&role=dual"
        val httpsDualAction = PairingLinkNormalizer.parse(httpsDual) as PairingLinkAction.Pair
        assertEquals("dual", httpsDualAction.roleHint)
        assertEquals(PairingRole.Dual, PairingStore.parsePairingTarget(httpsDualAction.normalizedUri).role)
    }
}
