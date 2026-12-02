package com.wangzan101.mika.botstudio

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URLEncoder
import javax.net.ssl.SSLHandshakeException

class PairingStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val sampleToken = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcde" // 43 chars
    private val samplePin = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

    @Test
    fun parsesQrHashDeepLinkAndManualTailscaleUrls() {
        val encodedPin = URLEncoder.encode(samplePin, "UTF-8")
        val encodedRelay = URLEncoder.encode("https://relay.example.com/jarvis", "UTF-8")
        val qrUrl = "https://100.64.12.34:39281/phone/#pair=$sampleToken&spki=$encodedPin&relay=$encodedRelay"

        val parsedQr = PairingStore.parsePairingTarget(qrUrl)
        assertEquals("https://100.64.12.34:39281", parsedQr.origin)
        assertEquals("100.64.12.34", parsedQr.host)
        assertEquals(sampleToken, parsedQr.token)
        assertEquals(samplePin, parsedQr.spkiPin)
        assertEquals("https://relay.example.com/jarvis", parsedQr.relayUrl)

        val deepLink = "openbot://pair?url=${URLEncoder.encode("https://192.168.1.42:8443", "UTF-8")}" +
            "&token=$sampleToken&spki=$encodedPin"
        val parsedDeep = PairingStore.parsePairingTarget(deepLink)
        assertEquals("https://192.168.1.42:8443", parsedDeep.origin)
        assertEquals(sampleToken, parsedDeep.token)
        assertEquals(samplePin, parsedDeep.spkiPin)

        val manualLan = PairingStore.parsePairingTarget("192.168.50.8:8443", fallbackToken = sampleToken)
        assertEquals("https://192.168.50.8:8443", manualLan.origin)
        assertEquals(sampleToken, manualLan.token)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPlainHttpForNonLoopbackHost() {
        PairingStore.parsePairingTarget("http://192.168.1.10:8443/phone/#pair=$sampleToken")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedToken() {
        PairingStore.parsePairingTarget("https://100.64.0.5:8443/phone/#pair=short_token")
    }

    @Test
    fun pairExchangeSendsP256SpkiWithoutAuthOrCookieAndEncryptsPersistence() = runTest {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("tls1"))
        try {
            val serverE2eeKey = E2eeCrypto.encodeSpkiB64(E2eeCrypto.generateP256KeyPair().public)
            val deviceId = "device_0123456789abcdef0123456789abcdef"
            val bearer = "device_" + "ab".repeat(32)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "ok": true,
                          "deviceId": "$deviceId",
                          "bearerToken": "$bearer",
                          "expiresAt": 1999999999000,
                          "spkiPin": "${tls.spkiPin}",
                          "serverPubKeySpkiB64": "$serverE2eeKey",
                          "sessionEpoch": 4,
                          "primaryBotId": "bot-main",
                          "capabilities": ["jarvis.v1", "a2ui.cas.v1", "reverse-mcp.v1", "e2ee.p256.v1"]
                        }
                        """.trimIndent(),
                    ),
            )

            val storeDir = tempFolder.newFolder("pairing")
            val keyBackend = SoftwareDeviceKeyBackend()
            val store = PairingStore(
                dir = storeDir,
                cipher = BotStudioTestSupport.memoryAesCipher(),
                keyBackend = keyBackend,
            )

            val url = "https://127.0.0.1:${server.port}/phone/#pair=$sampleToken&spki=${URLEncoder.encode(tls.spkiPin, "UTF-8")}"
            val creds = store.pair(url, deviceName = "Pixel Test")

            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/mobile/pair/exchange", recorded.path)
            assertNull("Authorization must be omitted at /pair/exchange", recorded.getHeader("Authorization"))
            assertNull("Cookie must be omitted at /pair/exchange", recorded.getHeader("Cookie"))

            val reqJson = JarvisProtocol.decode<PairExchangeRequest>(recorded.body.readUtf8())
            assertEquals(sampleToken, reqJson.token)
            assertEquals("Pixel Test", reqJson.deviceName)
            assertEquals("android", reqJson.platform)
            assertEquals(keyBackend.publicKeySpkiB64(), reqJson.publicKeySpkiB64)

            assertEquals(deviceId, creds.deviceId)
            assertEquals(bearer, creds.bearerToken)
            assertEquals("bot-main", creds.primaryBotId)
            assertEquals(4L, creds.sessionEpoch)
            assertEquals(tls.spkiPin, creds.spkiPin)
            assertEquals(PairingRole.Client, creds.role)
            assertFalse(creds.phoneBotEnabled)
            assertFalse(creds.desktopPhoneBotAllowed)
            assertFalse(creds.effectivePhoneBotActive)
            assertFalse("reverse-mcp.v1" in creds.capabilities)
            assertEquals("client", reqJson.role)
            assertTrue(store.config.value.paired)

            // Verify encrypted file on disk does NOT contain plaintext bearer token or any API keys.
            val diskBytes = File(storeDir, "botstudio-pairing.bin").readBytes()
            val diskStr = String(diskBytes, Charsets.ISO_8859_1)
            assertFalse(diskStr.contains(bearer))
            assertFalse(diskStr.contains("sk-"))
            assertNotNull(store.credentials())

            store.clear()
            assertFalse(store.config.value.paired)
            assertNull(store.credentials())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun wrongSpkiPinFailsTlsHandshakeClosed() = runTest {
        val (server, _) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("tls_bad"))
        try {
            val store = PairingStore(
                dir = tempFolder.newFolder("pairing_bad"),
                cipher = BotStudioTestSupport.memoryAesCipher(),
                keyBackend = SoftwareDeviceKeyBackend(),
            )
            val wrongPin = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="
            val url = "https://127.0.0.1:${server.port}/phone/#pair=$sampleToken&spki=${URLEncoder.encode(wrongPin, "UTF-8")}"
            var thrown: Throwable? = null
            try {
                store.pair(url)
            } catch (t: Throwable) {
                thrown = t
            }
            assertTrue("Expected TLS handshake failure, got $thrown", thrown is SSLHandshakeException || thrown is javax.net.ssl.SSLPeerUnverifiedException || thrown is java.io.IOException)
            assertEquals(0, server.requestCount)
            assertFalse(store.config.value.paired)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun caSignedChainAcceptsLeafAndCaPinsWhileRejectingForgedChainsAndMissingSans() = runTest {
        val chainFixture = BotStudioTestSupport.generateCaSignedChain(tempFolder.newFolder("ca_chain"))
        val attacker = BotStudioTestSupport.generateKeyMaterial(
            tempDir = tempFolder.newFolder("attacker"),
            name = "attacker",
            dname = "CN=Attacker",
            sanExt = "SAN=IP:127.0.0.1,DNS:localhost",
            isCa = false,
        )
        val noSanLeaf = BotStudioTestSupport.generateKeyMaterial(
            tempDir = tempFolder.newFolder("nosan"),
            name = "nosan",
            dname = "CN=NoSAN",
            sanExt = null,
            isCa = false,
        )

        fun validPairBody(pin: String) = """
            {
              "ok": true,
              "deviceId": "device_0123456789abcdef0123456789abcdef",
              "bearerToken": "device_${"cd".repeat(32)}",
              "expiresAt": 1999999999000,
              "spkiPin": "$pin",
              "sessionEpoch": 1,
              "primaryBotId": "bot-main"
            }
        """.trimIndent()

        // 1. Valid [realDesktopLeaf, realDesktopCA] succeeds when pinning leaf SPKI OR CA SPKI.
        val validServer = MockWebServer().apply {
            useHttps(chainFixture.sslContext.socketFactory, false)
            start()
        }
        try {
            validServer.enqueue(MockResponse().setResponseCode(200).setBody(validPairBody(chainFixture.leaf.spkiPin)))
            val storeLeaf = PairingStore(
                dir = tempFolder.newFolder("p_valid_leaf"),
                cipher = BotStudioTestSupport.memoryAesCipher(),
                keyBackend = SoftwareDeviceKeyBackend(),
            )
            val leafUrl = "https://127.0.0.1:${validServer.port}/phone/#pair=$sampleToken&spki=${URLEncoder.encode(chainFixture.leaf.spkiPin, "UTF-8")}"
            val credsLeaf = storeLeaf.pair(leafUrl)
            assertEquals("device_0123456789abcdef0123456789abcdef", credsLeaf.deviceId)

            validServer.enqueue(MockResponse().setResponseCode(200).setBody(validPairBody(chainFixture.leaf.spkiPin)))
            val storeCa = PairingStore(
                dir = tempFolder.newFolder("p_valid_ca"),
                cipher = BotStudioTestSupport.memoryAesCipher(),
                keyBackend = SoftwareDeviceKeyBackend(),
            )
            val caUrl = "https://127.0.0.1:${validServer.port}/phone/#pair=$sampleToken&ca_spki=${URLEncoder.encode(chainFixture.ca.spkiPin, "UTF-8")}"
            val credsCa = storeCa.pair(caUrl)
            assertEquals("device_0123456789abcdef0123456789abcdef", credsCa.deviceId)
        } finally {
            validServer.shutdown()
        }

        // 2. Forged chain [attackerLeaf(SAN=127.0.0.1), realDesktopLeaf] MUST be rejected when pinning realDesktopLeaf.
        val forgedLeafCtx = BotStudioTestSupport.buildSslContextFromChain(
            attacker.privateKey,
            arrayOf(attacker.cert, chainFixture.leaf.cert),
        )
        val forgedLeafServer = MockWebServer().apply {
            useHttps(forgedLeafCtx.socketFactory, false)
            start()
        }
        try {
            val store = PairingStore(
                dir = tempFolder.newFolder("p_forged_leaf"),
                cipher = BotStudioTestSupport.memoryAesCipher(),
                keyBackend = SoftwareDeviceKeyBackend(),
            )
            val url = "https://127.0.0.1:${forgedLeafServer.port}/phone/#pair=$sampleToken&spki=${URLEncoder.encode(chainFixture.leaf.spkiPin, "UTF-8")}"
            val thrown = runCatching { store.pair(url) }.exceptionOrNull()
            assertTrue(
                "Expected SSLHandshakeException/SSLPeerUnverifiedException for [attackerLeaf, realDesktopLeaf], got $thrown",
                thrown is SSLHandshakeException || thrown is javax.net.ssl.SSLPeerUnverifiedException || thrown is java.io.IOException,
            )
            assertEquals(0, forgedLeafServer.requestCount)
            assertFalse(store.config.value.paired)
        } finally {
            forgedLeafServer.shutdown()
        }

        // 3. Forged chain [attackerLeaf(SAN=127.0.0.1), realDesktopCA] MUST be rejected when pinning realDesktopCA.
        val forgedCaCtx = BotStudioTestSupport.buildSslContextFromChain(
            attacker.privateKey,
            arrayOf(attacker.cert, chainFixture.ca.cert),
        )
        val forgedCaServer = MockWebServer().apply {
            useHttps(forgedCaCtx.socketFactory, false)
            start()
        }
        try {
            val store = PairingStore(
                dir = tempFolder.newFolder("p_forged_ca"),
                cipher = BotStudioTestSupport.memoryAesCipher(),
                keyBackend = SoftwareDeviceKeyBackend(),
            )
            val url = "https://127.0.0.1:${forgedCaServer.port}/phone/#pair=$sampleToken&ca_spki=${URLEncoder.encode(chainFixture.ca.spkiPin, "UTF-8")}"
            val thrown = runCatching { store.pair(url) }.exceptionOrNull()
            assertTrue(
                "Expected SSLHandshakeException/SSLPeerUnverifiedException for [attackerLeaf, realDesktopCA], got $thrown",
                thrown is SSLHandshakeException || thrown is javax.net.ssl.SSLPeerUnverifiedException || thrown is java.io.IOException,
            )
            assertEquals(0, forgedCaServer.requestCount)
            assertFalse(store.config.value.paired)
        } finally {
            forgedCaServer.shutdown()
        }

        // 4. Leaf cert missing subjectAlternativeNames MUST be rejected even if SPKI pin matches.
        val noSanCtx = BotStudioTestSupport.buildSslContextFromChain(
            noSanLeaf.privateKey,
            arrayOf(noSanLeaf.cert),
        )
        val noSanServer = MockWebServer().apply {
            useHttps(noSanCtx.socketFactory, false)
            start()
        }
        try {
            val store = PairingStore(
                dir = tempFolder.newFolder("p_no_san"),
                cipher = BotStudioTestSupport.memoryAesCipher(),
                keyBackend = SoftwareDeviceKeyBackend(),
            )
            val url = "https://127.0.0.1:${noSanServer.port}/phone/#pair=$sampleToken&spki=${URLEncoder.encode(noSanLeaf.spkiPin, "UTF-8")}"
            val thrown = runCatching { store.pair(url) }.exceptionOrNull()
            assertTrue(
                "Expected SSLPeerUnverifiedException/SSLHandshakeException for leaf missing SAN, got $thrown",
                thrown is javax.net.ssl.SSLPeerUnverifiedException || thrown is SSLHandshakeException || thrown is java.io.IOException,
            )
            assertEquals(0, noSanServer.requestCount)
            assertFalse(store.config.value.paired)
        } finally {
            noSanServer.shutdown()
        }
    }

    @Test
    fun parsesRolesFailClosedAndDecodesLegacyCredentialsWithoutRoleFields() {
        val encodedPin = URLEncoder.encode(samplePin, "UTF-8")
        val baseOrigin = URLEncoder.encode("https://192.168.1.42:8443", "UTF-8")

        assertEquals(
            PairingRole.Client,
            PairingStore.parsePairingTarget("openbot://pair?url=$baseOrigin&token=$sampleToken").role,
        )
        assertEquals(
            PairingRole.Client,
            PairingStore.parsePairingTarget("openbot://pair?url=$baseOrigin&token=$sampleToken&role=unknown_superadmin").role,
        )
        assertEquals(
            PairingRole.PhoneBot,
            PairingStore.parsePairingTarget("openbot://pair?url=$baseOrigin&token=$sampleToken&spki=$encodedPin&role=phonebot").role,
        )
        assertEquals(
            PairingRole.Dual,
            PairingStore.parsePairingTarget("https://100.64.12.34:39281/phone/#pair=$sampleToken&spki=$encodedPin&role=dual").role,
        )

        // Legacy JSON persisted before Dual-Mode QR fields existed MUST decode Fail-Closed as Client.
        val legacyJson = """
            {
              "origin": "https://192.168.1.42:8443",
              "hostLabel": "192.168.1.42:8443",
              "deviceId": "device_legacy",
              "bearerToken": "device_${"aa".repeat(32)}",
              "expiresAt": 1999999999000
            }
        """.trimIndent()
        val decoded = JarvisProtocol.decode<PairingCredentials>(legacyJson)
        assertEquals(PairingRole.Client, decoded.role)
        assertFalse(decoded.phoneBotEnabled)
        assertFalse(decoded.desktopPhoneBotAllowed)
        assertFalse(decoded.effectivePhoneBotActive)
    }

    @Test
    fun enforcesMonotonicRoleNarrowingAndTwoKeyPhoneBotPersistence() = runTest {
        val (server, tls) = BotStudioTestSupport.startTlsMockServer(tempFolder.newFolder("tls_roles"))
        try {
            val store = PairingStore(
                dir = tempFolder.newFolder("pairing_roles"),
                cipher = BotStudioTestSupport.memoryAesCipher(),
                keyBackend = SoftwareDeviceKeyBackend(),
            )
            val encodedPin = URLEncoder.encode(tls.spkiPin, "UTF-8")
            val originEnc = URLEncoder.encode("https://127.0.0.1:${server.port}", "UTF-8")

            // 1. Client QR cannot escalate locally to PhoneBot or Dual (zero HTTP calls).
            val clientEscalation = runCatching {
                store.pair(
                    "openbot://pair?url=$originEnc&token=$sampleToken&spki=$encodedPin&role=client",
                    selectedRole = PairingRole.Dual,
                )
            }.exceptionOrNull()
            assertTrue(clientEscalation is PairingException && clientEscalation.code == "PAIR_ROLE_ESCALATION_FORBIDDEN")
            assertEquals(0, server.requestCount)

            // 2. PhoneBot QR cannot escalate locally to Client or Dual (zero HTTP calls).
            val pbEscalation = runCatching {
                store.pair(
                    "openbot://pair?url=$originEnc&token=$sampleToken&spki=$encodedPin&role=phonebot",
                    selectedRole = PairingRole.Client,
                )
            }.exceptionOrNull()
            assertTrue(pbEscalation is PairingException && pbEscalation.code == "PAIR_ROLE_ESCALATION_FORBIDDEN")
            assertEquals(0, server.requestCount)

            // 3. PhoneBot QR with Pair & Enable Later (enablePhoneBot = false) -> desktopAllowed=true, phoneBotEnabled=false
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "ok": true,
                      "deviceId": "device_pb_1",
                      "bearerToken": "device_${"11".repeat(32)}",
                      "expiresAt": 1999999999000,
                      "spkiPin": "${tls.spkiPin}",
                      "sessionEpoch": 2,
                      "role": "phonebot",
                      "clientEnabled": false,
                      "phoneBotEnabled": true,
                      "capabilities": ["jarvis.v1", "reverse-mcp.v1"]
                    }
                    """.trimIndent(),
                ),
            )
            val pbCreds = store.pair(
                "openbot://pair?url=$originEnc&token=$sampleToken&spki=$encodedPin&role=phonebot",
                deviceName = "PhoneBot Node",
                selectedRole = PairingRole.PhoneBot,
                enablePhoneBot = false,
            )
            val pbReq = JarvisProtocol.decode<PairExchangeRequest>(server.takeRequest().body.readUtf8())
            assertEquals("phonebot", pbReq.role)
            assertEquals(PairingRole.PhoneBot, pbCreds.role)
            assertTrue(pbCreds.desktopPhoneBotAllowed)
            assertFalse(pbCreds.phoneBotEnabled)
            assertFalse(pbCreds.effectivePhoneBotActive)
            assertNull(pbCreds.primaryBotId)

            // Toggling PhoneBot ON locally activates effectivePhoneBotActive without re-pairing.
            val toggledOn = store.updatePhoneBotEnabled(true)
            assertNotNull(toggledOn)
            assertTrue(toggledOn!!.effectivePhoneBotActive)
            assertTrue(store.config.value.effectivePhoneBotActive)

            // Desktop revocation updates desktopPhoneBotAllowed=false while preserving phoneBotEnabled=true.
            val revoked = store.updateDesktopPhoneBotState(PairingRole.PhoneBot, desktopAllowed = false)
            assertNotNull(revoked)
            assertTrue(revoked!!.phoneBotEnabled)
            assertFalse(revoked.desktopPhoneBotAllowed)
            assertFalse(revoked.effectivePhoneBotActive)
            assertFalse("reverse-mcp.v1" in revoked.capabilities)

            // 4. Dual QR downgraded to Client sends role="client" and blocks updatePhoneBotEnabled(true).
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "ok": true,
                      "deviceId": "device_dual_down",
                      "bearerToken": "device_${"22".repeat(32)}",
                      "expiresAt": 1999999999000,
                      "spkiPin": "${tls.spkiPin}",
                      "sessionEpoch": 3,
                      "primaryBotId": "bot-main",
                      "role": "client",
                      "clientEnabled": true,
                      "phoneBotEnabled": false,
                      "capabilities": ["jarvis.v1", "a2ui.cas.v1"]
                    }
                    """.trimIndent(),
                ),
            )
            val downCreds = store.pair(
                "https://127.0.0.1:${server.port}/phone/#pair=$sampleToken&spki=$encodedPin&role=dual",
                selectedRole = PairingRole.Client,
                enablePhoneBot = false,
            )
            val downReq = JarvisProtocol.decode<PairExchangeRequest>(server.takeRequest().body.readUtf8())
            assertEquals("client", downReq.role)
            assertEquals(PairingRole.Client, downCreds.role)
            assertFalse(downCreds.effectivePhoneBotActive)
            assertNull("Client role must reject updatePhoneBotEnabled(true)", store.updatePhoneBotEnabled(true))
        } finally {
            server.shutdown()
        }
    }
}
