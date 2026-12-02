package com.wangzan101.mika.botstudio

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

object JarvisProtocol {
    const val JARVIS_PROTOCOL = "openbot.jarvis.v1"
    const val JARVIS_WS_PATH = "/v1/jarvis/ws"
    const val PROTOCOL_VERSION = "jarvis.v1"
    const val E2EE_ALG = "ECDH-P256-AES256GCM"
    const val E2EE_HKDF_INFO = "openbot.jarvis.v1.e2ee"

    const val PRIORITY_P0 = 0
    const val PRIORITY_P1 = 1
    const val PRIORITY_P2 = 2
    const val PRIORITY_P3 = 3

    const val STREAM_CONTROL = "control"
    const val STREAM_A2UI = "a2ui"
    const val STREAM_AGUI = "agui"
    const val STREAM_REVERSE_MCP = "reverse_mcp"
    const val STREAM_VIEWPORT = "viewport"
    const val STREAM_AUDIO = "audio"

    val CAPABILITIES: List<String> = listOf(
        "jarvis.v1",
        "a2ui.cas.v1",
        "reverse-mcp.v1",
        "e2ee.p256.v1",
    )

    fun capabilitiesFor(reverseMcpEnabled: Boolean): List<String> =
        if (reverseMcpEnabled) CAPABILITIES else CAPABILITIES.filterNot { it == "reverse-mcp.v1" }

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    inline fun <reified T> encodePayload(value: T): JsonObject =
        json.encodeToJsonElement(value).jsonObject

    inline fun <reified T> decodePayload(obj: JsonObject): T =
        json.decodeFromJsonElement(obj)

    inline fun <reified T> encode(value: T): String =
        json.encodeToString(value)

    inline fun <reified T> decode(raw: String): T =
        json.decodeFromString(raw)
}

/** RFC 9562 UUIDv7 generator and validator (lowercase 8-4-7xxx-[89ab]xxx-12). */
object UuidV7 {
    private val secureRandom = SecureRandom()
    private val pattern = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)

    fun generate(nowMs: Long = System.currentTimeMillis(), random: SecureRandom = secureRandom): String {
        val ts48 = nowMs and 0xFFFF_FFFF_FFFFL
        val randA = random.nextInt(1 shl 12).toLong() and 0x0FFFL
        val randB = random.nextLong() and 0x3FFF_FFFF_FFFF_FFFFL
        val msb = (ts48 shl 16) or 0x7000L or randA
        val lsb = (0x2L shl 62) or randB
        return UUID(msb, lsb).toString().lowercase(Locale.ROOT)
    }

    fun isValid(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        return pattern.matches(value.trim())
    }

    fun normalize(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val trimmed = value.trim()
        return if (pattern.matches(trimmed)) trimmed.lowercase(Locale.ROOT) else null
    }
}

/** Exact canonical signing string matching Desktop `remote-control-service.js:284-303`. */
object ApprovalCanonical {
    private val sha256HexRegex = Regex("^[a-f0-9]{64}$")

    fun build(
        approvalId: String,
        actionDigestSha256: String,
        workspaceRealPath: String,
        expiresAt: Long,
        decision: String,
    ): String {
        require(decision == "approve" || decision == "deny") { "Invalid approval decision: $decision" }
        require(approvalId.isNotEmpty() && !hasUnsafeDelimiter(approvalId)) { "Invalid approval_id" }
        require(sha256HexRegex.matches(actionDigestSha256)) { "Invalid action_digest_sha256" }
        require(workspaceRealPath.isNotEmpty() && !hasUnsafeDelimiter(workspaceRealPath)) { "Invalid workspace_real_path" }
        require(expiresAt > 0L) { "Invalid expires_at" }
        return "$approvalId|$actionDigestSha256|$workspaceRealPath|$expiresAt|$decision"
    }

    fun hasUnsafeDelimiter(value: String): Boolean =
        value.any { it == '|' || it == '\u0000' || it == '\r' || it == '\n' }
}

/**
 * SPKI SHA-256 pinning helper for Desktop's self-signed `OpenBot Personal Device CA`.
 * Wire pins are raw 44-char standard Base64 SHA-256 digests without `sha256/` prefix.
 */
object PinnedTlsSupport {
    private val base64Regex = Regex("^[A-Za-z0-9+/]+={0,2}$")

    fun computeSpkiPin(certificate: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded)
        return Base64.getEncoder().encodeToString(digest)
    }

    fun normalizePin(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val stripped = if (trimmed.startsWith("sha256/", ignoreCase = true)) trimmed.substring(7) else trimmed
        if (stripped.length != 44 || !base64Regex.matches(stripped)) return null
        val decoded = runCatching { Base64.getDecoder().decode(stripped) }.getOrNull() ?: return null
        return if (decoded.size == 32 && Base64.getEncoder().encodeToString(decoded) == stripped) stripped else null
    }

    fun configureClient(
        baseClient: OkHttpClient,
        pins: Set<String>,
        pinnedHost: String? = null,
    ): OkHttpClient {
        val normalizedPins = pins.mapNotNull(::normalizePin).toSet()
        if (normalizedPins.isEmpty()) {
            // No pin configured: fail-closed using standard platform system trust manager.
            return baseClient
        }
        val trustManager = PinnedX509TrustManager(normalizedPins)
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), SecureRandom())
        }
        val verifier = HostnameVerifier { hostname, session ->
            val rawCerts = runCatching { session.peerCertificates }.getOrNull() ?: return@HostnameVerifier false
            if (rawCerts.isEmpty() || rawCerts.any { it !is X509Certificate }) return@HostnameVerifier false
            val certs = rawCerts.filterIsInstance<X509Certificate>()
            if (!verifyPinnedChain(certs, normalizedPins)) return@HostnameVerifier false
            verifyPeerHostname(hostname, certs.first())
        }
        val builder = baseClient.newBuilder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(verifier)
        // Note: PinnedX509TrustManager + HostnameVerifier validate leaf/CA SPKI pins directly on the raw
        // certificate chain; do not attach OkHttp CertificatePinner because BasicCertificateChainCleaner
        // strips self-signed personal CA chains whose root is absent from Android's system trust store.
        return builder.build()
    }

    internal fun verifyPinnedChain(
        chain: List<X509Certificate>,
        allowedPins: Set<String>,
    ): Boolean {
        if (chain.isEmpty() || allowedPins.isEmpty()) return false
        for (cert in chain) {
            if (runCatching { cert.checkValidity() }.isFailure) return false
        }
        if (computeSpkiPin(chain[0]) in allowedPins) {
            return true
        }
        for (k in 1 until chain.size) {
            val anchor = chain[k]
            if (anchor.basicConstraints < 0) continue
            val anchorKeyUsage = anchor.keyUsage
            if (anchorKeyUsage != null && (anchorKeyUsage.size <= 5 || !anchorKeyUsage[5])) continue
            if (computeSpkiPin(anchor) !in allowedPins) continue

            var validPath = true
            for (i in 0 until k) {
                val subject = chain[i]
                val issuer = chain[i + 1]
                if (issuer.basicConstraints < 0) {
                    validPath = false
                    break
                }
                val issuerKeyUsage = issuer.keyUsage
                if (issuerKeyUsage != null && (issuerKeyUsage.size <= 5 || !issuerKeyUsage[5])) {
                    validPath = false
                    break
                }
                if (subject.issuerX500Principal != issuer.subjectX500Principal) {
                    validPath = false
                    break
                }
                if (runCatching { subject.verify(issuer.publicKey) }.isFailure) {
                    validPath = false
                    break
                }
            }
            if (validPath) return true
        }
        return false
    }

    private fun verifyPeerHostname(
        hostname: String,
        leaf: X509Certificate,
    ): Boolean {
        val sans = runCatching { leaf.subjectAlternativeNames }.getOrNull()
        if (sans == null || sans.isEmpty()) {
            return false
        }
        val hostIp = parseIpLiteral(hostname)
        for (entry in sans) {
            if (entry.size < 2) continue
            val type = (entry[0] as? Number)?.toInt() ?: continue
            val value = entry[1]?.toString()?.trim() ?: continue
            if (type == 7 && hostIp != null) {
                val sanIp = parseIpLiteral(value)
                if (sanIp != null && sanIp == hostIp) return true
            } else if (type == 2 && hostIp == null) {
                if (matchesDnsName(hostname, value)) return true
            }
        }
        return false
    }

    private fun parseIpLiteral(host: String): InetAddress? {
        val clean = host.trim().trimStart('[').trimEnd(']')
        if (clean.isEmpty()) return null
        val looksLikeIp = clean.all { it.isDigit() || it == '.' } || ':' in clean
        if (!looksLikeIp) return null
        return runCatching { InetAddress.getByName(clean) }.getOrNull()
    }

    private fun matchesDnsName(hostname: String, pattern: String): Boolean {
        val h = hostname.trimEnd('.').lowercase(Locale.ROOT)
        val p = pattern.trimEnd('.').lowercase(Locale.ROOT)
        if (h == p) return true
        if (!p.startsWith("*.")) return false
        val suffix = p.removePrefix("*")
        if (!h.endsWith(suffix)) return false
        val prefix = h.removeSuffix(suffix)
        return prefix.isNotEmpty() && '.' !in prefix
    }

    private class PinnedX509TrustManager(
        private val allowedPins: Set<String>,
    ) : X509TrustManager {
        private val systemManager: X509TrustManager? = runCatching {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        }.getOrNull()

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            systemManager?.checkClientTrusted(chain, authType)
                ?: throw CertificateException("Client certificates not supported")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            if (chain.isNullOrEmpty()) throw CertificateException("Empty server certificate chain")
            for (cert in chain) {
                cert.checkValidity()
            }
            if (!verifyPinnedChain(chain.toList(), allowedPins)) {
                throw CertificateException("Server certificate chain does not match pinned SPKI or fails chain verification")
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> =
            systemManager?.acceptedIssuers ?: emptyArray()
    }
}

/**
 * Option B E2EE (`ECDH-P256-AES256GCM`, `HKDF-SHA256`, `info = "openbot.jarvis.v1.e2ee"`),
 * byte-for-byte compatible with Desktop `remote-control-service.js:258-407`.
 */
object E2eeCrypto {
    private val secureRandom = SecureRandom()
    private val secp256r1Order = java.math.BigInteger(
        "FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551",
        16,
    )

    fun generateP256KeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        return gen.generateKeyPair()
    }

    fun encodeSpkiB64(publicKey: PublicKey): String =
        Base64.getEncoder().encodeToString(publicKey.encoded)

    fun decodeP256Spki(spkiB64: String): ECPublicKey {
        val der = Base64.getDecoder().decode(spkiB64)
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der)) as? ECPublicKey
            ?: throw IllegalArgumentException("Key is not an EC public key")
        val params = key.params
        require(params.curve.field.fieldSize == 256 && params.order == secp256r1Order) {
            "Key must be P-256 (secp256r1)"
        }
        return key
    }

    fun deriveSessionKey(
        privateKey: PrivateKey,
        peerPublicKeySpkiB64: String,
        salt: ByteArray,
        info: String = JarvisProtocol.E2EE_HKDF_INFO,
    ): ByteArray {
        val peerKey = decodeP256Spki(peerPublicKeySpkiB64)
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peerKey, true)
        val sharedSecret = agreement.generateSecret()
        return try {
            hkdfSha256(sharedSecret, salt, info.toByteArray(Charsets.UTF_8), 32)
        } finally {
            sharedSecret.fill(0)
        }
    }

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        require(length in 1..(255 * 32)) { "Invalid HKDF length" }
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prkMac = Mac.getInstance("HmacSHA256")
        prkMac.init(SecretKeySpec(actualSalt, "HmacSHA256"))
        val prk = prkMac.doFinal(ikm)
        return try {
            val out = ByteArray(length)
            var t = ByteArray(0)
            var offset = 0
            var counter = 1
            val expandMac = Mac.getInstance("HmacSHA256")
            expandMac.init(SecretKeySpec(prk, "HmacSHA256"))
            while (offset < length) {
                expandMac.reset()
                expandMac.update(t)
                expandMac.update(info)
                expandMac.update(counter.toByte())
                t = expandMac.doFinal()
                val copyLen = minOf(t.size, length - offset)
                System.arraycopy(t, 0, out, offset, copyLen)
                offset += copyLen
                counter++
            }
            out
        } finally {
            prk.fill(0)
        }
    }

    fun encryptEnvelope(plaintextUtf8: String, key: ByteArray, aad: ByteArray? = null): E2eeEnvelope {
        require(key.size == 32) { "AES-256-GCM requires a 32-byte key" }
        val iv = ByteArray(12).also(secureRandom::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        if (aad != null && aad.isNotEmpty()) cipher.updateAAD(aad)
        val combined = cipher.doFinal(plaintextUtf8.toByteArray(Charsets.UTF_8))
        val ctLen = combined.size - 16
        require(ctLen >= 0) { "Invalid GCM output" }
        val ct = combined.copyOfRange(0, ctLen)
        val tag = combined.copyOfRange(ctLen, combined.size)
        return E2eeEnvelope(
            v = 1,
            alg = JarvisProtocol.E2EE_ALG,
            iv = Base64.getEncoder().encodeToString(iv),
            ct = Base64.getEncoder().encodeToString(ct),
            tag = Base64.getEncoder().encodeToString(tag),
        )
    }

    fun decryptEnvelope(envelope: E2eeEnvelope, key: ByteArray, aad: ByteArray? = null): String {
        require(envelope.v == 1 && envelope.alg == JarvisProtocol.E2EE_ALG) { "Unsupported E2EE envelope" }
        require(key.size == 32) { "AES-256-GCM requires a 32-byte key" }
        val iv = Base64.getDecoder().decode(envelope.iv)
        val ct = Base64.getDecoder().decode(envelope.ct)
        val tag = Base64.getDecoder().decode(envelope.tag)
        require(iv.size == 12 && tag.size == 16) { "Invalid E2EE IV or auth tag length" }
        val combined = ByteArray(ct.size + tag.size)
        System.arraycopy(ct, 0, combined, 0, ct.size)
        System.arraycopy(tag, 0, combined, ct.size, tag.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        if (aad != null && aad.isNotEmpty()) cipher.updateAAD(aad)
        val pt = cipher.doFinal(combined)
        return String(pt, Charsets.UTF_8)
    }

    fun generateSalt(bytes: Int = 16): ByteArray = ByteArray(bytes).also(secureRandom::nextBytes)
}

// --- Pairing Role & REST DTOs ---

/**
 * Dual-Mode QR pairing role (`client` | `phonebot` | `dual`).
 * Fail-Closed default is always [Client] when omitted or unrecognized.
 */
@Serializable
enum class PairingRole(val wire: String) {
    @SerialName("client")
    Client("client"),

    @SerialName("phonebot")
    PhoneBot("phonebot"),

    @SerialName("dual")
    Dual("dual");

    companion object {
        fun fromWire(raw: String?): PairingRole = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "phonebot" -> PhoneBot
            "dual" -> Dual
            else -> Client
        }

        fun fromWireOrNull(raw: String?): PairingRole? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "client" -> Client
            "phonebot" -> PhoneBot
            "dual" -> Dual
            else -> null
        }
    }
}

@Serializable
data class PairExchangeRequest(
    val token: String,
    val deviceName: String,
    val platform: String = "android",
    val publicKeySpkiB64: String,
    val role: String? = null,
)

@Serializable
data class PairExchangeResponse(
    val ok: Boolean = false,
    val deviceId: String = "",
    val bearerToken: String = "",
    val expiresAt: Long = 0L,
    val spkiPin: String? = null,
    val caSpkiPin: String? = null,
    val serverPubKeySpkiB64: String? = null,
    val sessionEpoch: Long = 1L,
    val primaryBotId: String? = null,
    val capabilities: List<String> = emptyList(),
    val role: String = "client",
    val clientEnabled: Boolean = true,
    val phoneBotEnabled: Boolean = false,
)

// --- WebSocket Envelopes & Control DTOs ---

@Serializable
data class JarvisEnvelope(
    val v: Int = 1,
    val stream: String,
    val priority: Int,
    val session_epoch: Long? = null,
    val seq_id: Long? = null,
    val client_mutation_id: String? = null,
    val type: String,
    val ts: Long = System.currentTimeMillis(),
    val payload: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class E2eeEnvelope(
    val v: Int = 1,
    val alg: String = JarvisProtocol.E2EE_ALG,
    val iv: String,
    val ct: String,
    val tag: String,
)

@Serializable
data class ReverseMcpCapabilityDto(
    val enabled: Boolean = false,
    val package_name: String? = null,
    val default_port: Int? = null,
)

@Serializable
data class E2eeHelloDto(
    val enabled: Boolean,
    val client_pub_spki_b64: String? = null,
    val hkdf_salt_b64: String? = null,
)

@Serializable
data class ControlHelloPayload(
    val device_id: String? = null,
    val last_session_epoch: Long? = null,
    val last_seq_id: Long? = null,
    val role: String? = null,
    val capabilities: List<String> = JarvisProtocol.capabilitiesFor(reverseMcpEnabled = false),
    val reverse_mcp: ReverseMcpCapabilityDto? = null,
    val e2ee: E2eeHelloDto? = null,
)

@Serializable
data class HelloAckE2eeDto(
    val enabled: Boolean = false,
    val supported: Boolean? = null,
    val alg: String? = null,
    val server_pub_spki_b64: String? = null,
    val hkdf_info: String? = null,
    val hkdf_salt_b64: String? = null,
)

@Serializable
data class HelloAckPayload(
    val session_epoch: Long = 0L,
    val seq_id: Long = 0L,
    val current_seq_id: Long = 0L,
    val resync_mode: String = "snapshot",
    val replayed_count: Int = 0,
    val primary_bot_id: String? = null,
    val capabilities: List<String> = emptyList(),
    val device_id: String? = null,
    val server_pub_spki_b64: String? = null,
    val e2ee: HelloAckE2eeDto? = null,
    val role: String = "client",
    val client_enabled: Boolean = true,
    val desktop_phonebot_allowed: Boolean = false,
    val phonebot_enabled: Boolean = false,
)

@Serializable
data class ControlRoleUpdatePayload(
    val phonebot_enabled: Boolean,
    val package_name: String? = null,
    val default_port: Int? = null,
)

@Serializable
data class ControlRoleStatePayload(
    val device_id: String? = null,
    val role: String = "client",
    val client_enabled: Boolean = true,
    val desktop_phonebot_allowed: Boolean = false,
    val phonebot_enabled: Boolean = false,
    val reason: String? = null,
)

@Serializable
data class ControlPingPongPayload(
    val ts: Long? = null,
    val echo_ts: Long? = null,
)

@Serializable
data class ControlErrorPayload(
    val code: String = "",
    val message: String = "",
)

@Serializable
data class RosterBotDto(
    val id: String,
    val name: String = "",
    val title: String? = null,
    val avatar: String? = null,
    val color: String? = null,
    val executionLocation: String? = null,
    val hostId: String = "",
    val hostLabel: String = "",
    val online: Boolean = true,
    val isPrimary: Boolean = false,
    val canSend: Boolean = true,
    val executorKind: String = "",
    val agentId: String? = null,
    val harness: String? = null,
    val statusReason: String? = null,
)

@Serializable
data class RosterHostDto(
    val hostId: String = "",
    val hostLabel: String = "",
    val kind: String = "",
    val online: Boolean = true,
)

@Serializable
data class DesktopMessageDto(
    val id: String = "",
    val role: String = "bot",
    val text: String = "",
    val ts: Long = 0L,
    val kind: String? = null,
    val runId: String? = null,
    val taskId: String? = null,
    val requestId: String? = null,
)

@Serializable
data class DesktopTaskDto(
    val task_id: String = "",
    val stream_id: String = "",
    val bot_id: String = "",
    val host_id: String? = null,
    val executor_kind: String = "local",
    val status: String = "queued",
    val raw_status: String? = null,
    val reason_code: String? = null,
    val replay_forbidden: Boolean = false,
    val client_mutation_id: String? = null,
    val created_at: Long = 0L,
    val updated_at: Long = 0L,
)

@Serializable
data class ApprovalRequestDto(
    val approval_id: String,
    val task_id: String = "",
    val run_id: String? = null,
    val bot_id: String = "",
    val title: String = "",
    val summary: String = "",
    val tool_name: String? = null,
    val risk_level: String = "confirm",
    val action_digest_sha256: String = "",
    val workspace_real_path: String = "",
    val expires_at: Long = 0L,
    val options: List<String> = listOf("approve", "deny"),
    val source: String? = null,
    val target_path: String? = null,
    val allow_directory: Boolean = false,
    val created_at: Long = 0L,
)

@Serializable
data class SnapshotResyncPayload(
    val session_epoch: Long = 0L,
    val seq_id: Long = 0L,
    val primary_bot_id: String? = null,
    val bots: List<RosterBotDto> = emptyList(),
    val hosts: List<RosterHostDto> = emptyList(),
    val messages: Map<String, List<DesktopMessageDto>> = emptyMap(),
    val active_tasks: List<DesktopTaskDto> = emptyList(),
    val pending_approvals: List<ApprovalRequestDto> = emptyList(),
)

@Serializable
data class RosterSnapshotPayload(
    val primary_bot_id: String? = null,
    val bots: List<RosterBotDto> = emptyList(),
    val hosts: List<RosterHostDto> = emptyList(),
)

@Serializable
data class ChatSendPayload(
    val target_bot_id: String? = null,
    val text: String,
    val mode: String? = null,
)

@Serializable
data class EstopPayload(
    val bot_id: String? = null,
    val task_id: String? = null,
)

@Serializable
data class EstopAckPayload(
    val ok: Boolean = true,
    val stopped_task_ids: List<String> = emptyList(),
    val denied_approval_ids: List<String> = emptyList(),
    val bot_id: String? = null,
    val client_mutation_id: String? = null,
)

@Serializable
data class TaskCancelPayload(
    val bot_id: String? = null,
    val task_id: String? = null,
    val stream_id: String? = null,
)

@Serializable
data class TaskCancelAckPayload(
    val ok: Boolean = true,
    val task_id: String? = null,
    val bot_id: String? = null,
    val status: String? = null,
    val reason_code: String? = null,
    val message: String? = null,
    val client_mutation_id: String? = null,
)

@Serializable
data class ApprovalResolvePayload(
    val approval_id: String,
    val decision: String,
    val signature_b64: String,
    val device_id: String,
    val action_digest_sha256: String,
    val workspace_real_path: String,
    val expires_at: Long,
)

@Serializable
data class ApprovalResolvedPayload(
    val approval_id: String,
    val task_id: String? = null,
    val bot_id: String? = null,
    val status: String = "",
    val decision: String = "",
    val reason: String = "",
    val device_id: String? = null,
    val client_mutation_id: String? = null,
)

@Serializable
data class UnknownOutcomePayload(
    val task_id: String? = null,
    val stream_id: String? = null,
    val bot_id: String? = null,
    val client_mutation_id: String? = null,
    val outcome: String = "unknown_outcome",
    val reason_code: String? = null,
    val message: String? = null,
    val replay_forbidden: Boolean = true,
)

@Serializable
data class ReverseMcpRequestPayload(
    val rpc_id: String = "",
    val x_hop_limit: Int? = null,
    val from_reverse_mcp: Boolean? = null,
    val headers: Map<String, String> = emptyMap(),
    val jsonrpc: JsonObject? = null,
)

@Serializable
data class ReverseMcpResponsePayload(
    val rpc_id: String,
    val x_hop_limit: Int = 1,
    val jsonrpc: JsonObject,
)

@Serializable
data class ReverseMcpCallbackPayload(
    val task_id: String,
    val status: String,
    val conversation: String? = null,
    val goal: String? = null,
    val answer: String? = null,
    val reason: String? = null,
    val question: String? = null,
    val options: List<String>? = null,
    val waiting_for: String? = null,
    val app: String? = null,
    val message: String? = null,
    val verified: Boolean? = null,
)

@Serializable
data class ViewportSubscribePayload(
    val bot_id: String? = null,
    val target: String = "desktop",
    val max_width: Int = 854,
    val max_height: Int = 480,
    val quality: Int = 60,
    val interval_ms: Int = 500,
    val ack_mode: Boolean = true,
)

@Serializable
data class ViewportAckPayload(
    val frame_id: String,
)

@Serializable
data class ViewportFramePayload(
    val frame_id: String = "",
    val bot_id: String? = null,
    val host_id: String? = null,
    val target: String = "desktop",
    val source: String? = null,
    val mime: String = "image/jpeg",
    val width: Int = 0,
    val height: Int = 0,
    val byte_length: Int = 0,
    val ts: Long = 0L,
    val jpeg_b64: String = "",
)

@Serializable
data class AudioStartPayload(
    val audio_id: String,
    val bot_id: String? = null,
    val codec: String = "pcm_s16le",
    val sample_rate: Int = 16000,
    val channels: Int = 1,
)

@Serializable
data class AudioChunkPayload(
    val audio_id: String,
    val seq: Int,
    val data_b64: String,
)

@Serializable
data class AudioStopPayload(
    val audio_id: String,
    val reason: String? = null,
)

@Serializable
data class AudioTranscriptPayload(
    val audio_id: String = "",
    val bot_id: String? = null,
    val text: String = "",
    val is_final: Boolean = true,
    val language: String? = null,
)

@Serializable
data class AudioErrorPayload(
    val audio_id: String? = null,
    val code: String = "",
    val message: String = "",
)
