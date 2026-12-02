package com.wangzan101.mika.botstudio

import com.wangzan101.mika.core.net.LocalHosts
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Parsed pairing target from QR `#pair=`, `openbot://pair`, or manual host entry. */
data class PairingTarget(
    val origin: String,
    val host: String,
    val token: String,
    val spkiPin: String? = null,
    val caSpkiPin: String? = null,
    val relayUrl: String? = null,
    val role: PairingRole = PairingRole.Client,
) {
    val pins: Set<String>
        get() = listOfNotNull(
            PinnedTlsSupport.normalizePin(spkiPin),
            PinnedTlsSupport.normalizePin(caSpkiPin),
        ).toSet()
}

/** Non-secret pairing metadata exposed via [StateFlow] to UI/session state. */
data class PairingConfig(
    val paired: Boolean = false,
    val origin: String = "",
    val hostLabel: String = "",
    val deviceId: String = "",
    val expiresAt: Long = 0L,
    val spkiPin: String? = null,
    val caSpkiPin: String? = null,
    val serverPubKeySpkiB64: String? = null,
    val sessionEpoch: Long = 0L,
    val primaryBotId: String? = null,
    val capabilities: List<String> = emptyList(),
    val relayUrl: String? = null,
    val role: PairingRole = PairingRole.Client,
    val phoneBotEnabled: Boolean = false,
    val desktopPhoneBotAllowed: Boolean = false,
) {
    val effectivePhoneBotActive: Boolean
        get() = paired && role != PairingRole.Client && phoneBotEnabled && desktopPhoneBotAllowed
}

/** Full decrypted pairing credentials including the device Bearer token (never desktop API keys). */
@Serializable
data class PairingCredentials(
    val origin: String,
    val hostLabel: String,
    val deviceId: String,
    val bearerToken: String,
    val expiresAt: Long,
    val spkiPin: String? = null,
    val caSpkiPin: String? = null,
    val serverPubKeySpkiB64: String? = null,
    val sessionEpoch: Long = 1L,
    val primaryBotId: String? = null,
    val capabilities: List<String> = emptyList(),
    val relayUrl: String? = null,
    val role: PairingRole = PairingRole.Client,
    val phoneBotEnabled: Boolean = false,
    val desktopPhoneBotAllowed: Boolean = false,
) {
    val effectivePhoneBotActive: Boolean
        get() = role != PairingRole.Client && phoneBotEnabled && desktopPhoneBotAllowed

    val pins: Set<String>
        get() = listOfNotNull(
            PinnedTlsSupport.normalizePin(spkiPin),
            PinnedTlsSupport.normalizePin(caSpkiPin),
        ).toSet()

    fun toConfig(): PairingConfig = PairingConfig(
        paired = true,
        origin = origin,
        hostLabel = hostLabel,
        deviceId = deviceId,
        expiresAt = expiresAt,
        spkiPin = spkiPin,
        caSpkiPin = caSpkiPin,
        serverPubKeySpkiB64 = serverPubKeySpkiB64,
        sessionEpoch = sessionEpoch,
        primaryBotId = primaryBotId,
        capabilities = capabilities,
        relayUrl = relayUrl,
        role = role,
        phoneBotEnabled = phoneBotEnabled,
        desktopPhoneBotAllowed = desktopPhoneBotAllowed,
    )
}

class PairingException(val code: String, message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Handles Bot Studio Desktop QR / deep-link / manual LAN & Tailscale pairing and persists
 * device credentials encrypted via `KeystoreKeyCipher("botstudio-pairing")` + [AtomicFiles].
 * Zero desktop model or tool API keys are ever accepted or stored.
 */
class PairingStore(
    private val dir: File,
    private val cipher: KeyCipher = KeystoreKeyCipher(KEYSTORE_CIPHER_ALIAS),
    private val keyBackend: DeviceKeyBackend = AndroidKeyStoreDeviceKeyBackend(),
    private val baseHttp: OkHttpClient = defaultHttpClient(),
) {
    private val file = File(dir, FILE_NAME)
    private val mutableConfig = MutableStateFlow(loadConfigSafe())
    val config: StateFlow<PairingConfig> = mutableConfig.asStateFlow()

    private fun loadConfigSafe(): PairingConfig =
        runCatching { readCredentials()?.toConfig() }.getOrNull() ?: PairingConfig()

    @Synchronized
    fun credentials(): PairingCredentials? = runCatching {
        val creds = readCredentials() ?: return null
        if (creds.toConfig() != mutableConfig.value) {
            mutableConfig.value = creds.toConfig()
        }
        creds
    }.getOrNull()

    fun devicePublicKeySpkiB64(): String = keyBackend.publicKeySpkiB64()

    suspend fun pair(
        rawLinkOrUrl: String,
        deviceName: String = DEFAULT_DEVICE_NAME,
        manualToken: String? = null,
        manualSpkiPin: String? = null,
        manualCaSpkiPin: String? = null,
        selectedRole: PairingRole? = null,
        enablePhoneBot: Boolean? = null,
    ): PairingCredentials {
        val target = parsePairingTarget(
            raw = rawLinkOrUrl,
            fallbackToken = manualToken,
            fallbackSpkiPin = manualSpkiPin,
            fallbackCaSpkiPin = manualCaSpkiPin,
        )
        return exchange(
            target = target,
            deviceName = deviceName,
            selectedRole = selectedRole,
            enablePhoneBot = enablePhoneBot,
        )
    }

    suspend fun exchange(
        target: PairingTarget,
        deviceName: String = DEFAULT_DEVICE_NAME,
        selectedRole: PairingRole? = null,
        enablePhoneBot: Boolean? = null,
    ): PairingCredentials = withContext(Dispatchers.IO) {
        val cleanName = deviceName.trim().take(80).ifEmpty { DEFAULT_DEVICE_NAME }
        require(cleanName.none { it.code < 0x20 || it.code == 0x7f }) { "Invalid device name" }

        val effectiveRequestedRole = selectedRole ?: target.role
        val roleAllowed = when (target.role) {
            PairingRole.Client -> effectiveRequestedRole == PairingRole.Client
            PairingRole.PhoneBot -> effectiveRequestedRole == PairingRole.PhoneBot
            PairingRole.Dual -> true
        }
        if (!roleAllowed) {
            throw PairingException(
                "PAIR_ROLE_ESCALATION_FORBIDDEN",
                "Requested role '${effectiveRequestedRole.wire}' cannot escalate beyond QR role '${target.role.wire}'",
            )
        }

        val publicKeySpkiB64 = keyBackend.publicKeySpkiB64()
        val reqBody = JarvisProtocol.encode(
            PairExchangeRequest(
                token = target.token,
                deviceName = cleanName,
                platform = "android",
                publicKeySpkiB64 = publicKeySpkiB64,
                role = effectiveRequestedRole.wire,
            ),
        )
        val uri = URI(target.origin)
        val pinnedClient = PinnedTlsSupport.configureClient(
            baseClient = baseHttp,
            pins = target.pins,
            pinnedHost = uri.host,
        )
        val exchangeUrl = "${target.origin}/api/mobile/pair/exchange"
        val request = Request.Builder()
            .url(exchangeUrl)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            // Explicitly forbid Authorization & Cookie headers per mobile-web-server.js contract.
            .post(reqBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val (statusCode, responseText) = pinnedClient.newCall(request).awaitString()
        val parsed = runCatching { JarvisProtocol.decode<PairExchangeResponse>(responseText) }.getOrNull()
        if (statusCode !in 200..299 || parsed == null || !parsed.ok) {
            val errCode = extractErrorCode(responseText) ?: "PAIR_EXCHANGE_HTTP_$statusCode"
            throw PairingException(errCode, "Pairing exchange failed (HTTP $statusCode, code=$errCode)")
        }
        if (parsed.deviceId.isBlank() || parsed.bearerToken.isBlank()) {
            throw PairingException("PAIR_INVALID_RESPONSE", "Missing deviceId or bearerToken in pairing response")
        }

        val respSpki = PinnedTlsSupport.normalizePin(parsed.spkiPin)
        val expectedSpki = PinnedTlsSupport.normalizePin(target.spkiPin)
        if (expectedSpki != null && respSpki != null && respSpki != expectedSpki) {
            throw PairingException("SPKI_PIN_MISMATCH", "Server SPKI pin in exchange response does not match QR pin")
        }

        val serverRole = PairingRole.fromWire(parsed.role)
        val effectiveRole = when (effectiveRequestedRole) {
            PairingRole.Client -> PairingRole.Client
            PairingRole.PhoneBot -> if (serverRole == PairingRole.PhoneBot) PairingRole.PhoneBot else PairingRole.Client
            PairingRole.Dual -> serverRole
        }
        val desktopAllowed = effectiveRole != PairingRole.Client && parsed.phoneBotEnabled
        val phoneEnabled = if (desktopAllowed) {
            (enablePhoneBot ?: parsed.phoneBotEnabled) && parsed.phoneBotEnabled
        } else {
            false
        }
        val effectiveCapabilities = if (desktopAllowed) {
            parsed.capabilities
        } else {
            parsed.capabilities.filterNot { it == "reverse-mcp.v1" }
        }

        val creds = PairingCredentials(
            origin = target.origin,
            hostLabel = formatHostLabel(uri),
            deviceId = parsed.deviceId,
            bearerToken = parsed.bearerToken,
            expiresAt = parsed.expiresAt,
            spkiPin = respSpki ?: expectedSpki,
            caSpkiPin = PinnedTlsSupport.normalizePin(parsed.caSpkiPin) ?: PinnedTlsSupport.normalizePin(target.caSpkiPin),
            serverPubKeySpkiB64 = parsed.serverPubKeySpkiB64?.takeIf { it.isNotBlank() },
            sessionEpoch = parsed.sessionEpoch.coerceAtLeast(1L),
            primaryBotId = if (effectiveRole == PairingRole.PhoneBot) null else parsed.primaryBotId?.takeIf { it.isNotBlank() },
            capabilities = effectiveCapabilities,
            relayUrl = target.relayUrl,
            role = effectiveRole,
            phoneBotEnabled = phoneEnabled,
            desktopPhoneBotAllowed = desktopAllowed,
        )
        saveCredentials(creds)
        creds
    }

    @Synchronized
    fun updatePhoneBotEnabled(enabled: Boolean): PairingCredentials? {
        val current = readCredentials() ?: return null
        if (current.role == PairingRole.Client) return null
        val updated = current.copy(phoneBotEnabled = enabled)
        if (updated != current) {
            saveCredentials(updated)
        }
        return updated
    }

    @Synchronized
    fun updateDesktopPhoneBotState(role: PairingRole?, desktopAllowed: Boolean): PairingCredentials? {
        val current = readCredentials() ?: return null
        val nextRole = role ?: current.role
        val nextDesktopAllowed = nextRole != PairingRole.Client && desktopAllowed
        val nextPhoneEnabled = if (nextRole == PairingRole.Client) false else current.phoneBotEnabled
        val nextCapabilities = if (nextDesktopAllowed) {
            if ("reverse-mcp.v1" in current.capabilities) current.capabilities else current.capabilities + "reverse-mcp.v1"
        } else {
            current.capabilities.filterNot { it == "reverse-mcp.v1" }
        }
        val updated = current.copy(
            role = nextRole,
            phoneBotEnabled = nextPhoneEnabled,
            desktopPhoneBotAllowed = nextDesktopAllowed,
            capabilities = nextCapabilities,
            primaryBotId = if (nextRole == PairingRole.PhoneBot) null else current.primaryBotId,
        )
        if (updated != current) {
            saveCredentials(updated)
        }
        return updated
    }

    @Synchronized
    fun updateSessionEpoch(epoch: Long, primaryBotId: String? = null) {
        val current = readCredentials() ?: return
        val updated = current.copy(
            sessionEpoch = maxOf(current.sessionEpoch, epoch),
            primaryBotId = primaryBotId ?: current.primaryBotId,
        )
        if (updated != current) {
            saveCredentials(updated)
        }
    }

    @Synchronized
    fun saveCredentials(credentials: PairingCredentials) {
        validateCredentials(credentials)
        val jsonStr = JarvisProtocol.encode(credentials)
        val bytes = jsonStr.toByteArray(Charsets.UTF_8)
        dir.mkdirs()
        val tmp = File(dir, "$FILE_NAME.tmp")
        try {
            val encrypted = cipher.encrypt(bytes)
            check(AtomicFiles.write(file, encrypted, durable = false, temp = tmp)) {
                "Failed to atomically write pairing file"
            }
            mutableConfig.value = credentials.toConfig()
        } finally {
            bytes.fill(0)
            tmp.delete()
        }
    }

    @Synchronized
    fun clear() {
        if (file.exists()) {
            file.delete()
        }
        mutableConfig.value = PairingConfig()
    }

    private fun readCredentials(): PairingCredentials? {
        if (!file.exists()) return null
        val bytes = cipher.decrypt(file.readBytes())
        return try {
            val creds = JarvisProtocol.decode<PairingCredentials>(bytes.toString(Charsets.UTF_8))
            validateCredentials(creds)
            creds
        } finally {
            bytes.fill(0)
        }
    }

    private fun validateCredentials(creds: PairingCredentials) {
        require(creds.origin.isNotBlank()) { "Pairing origin missing" }
        require(creds.deviceId.isNotBlank()) { "Pairing deviceId missing" }
        require(creds.bearerToken.isNotBlank()) { "Pairing bearerToken missing" }
        require(creds.role != PairingRole.Client || (!creds.phoneBotEnabled && !creds.desktopPhoneBotAllowed)) {
            "Client role cannot enable PhoneBot"
        }
    }

    private fun extractErrorCode(body: String): String? = runCatching {
        val obj = JarvisProtocol.json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject
        val err = obj?.get("error") as? kotlinx.serialization.json.JsonObject
        (err?.get("code") as? kotlinx.serialization.json.JsonPrimitive)?.content
    }.getOrNull()

    companion object {
        private const val FILE_NAME = "botstudio-pairing.bin"
        private const val KEYSTORE_CIPHER_ALIAS = "botstudio-pairing"
        private const val DEFAULT_DEVICE_NAME = "Android"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val PAIR_TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{43}$")

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .build()

        /**
         * Parses:
         * - `https://<host>:<port>/phone/#pair=<token>&spki=<b64>[&ca_spki=...][&relay=...]`
         * - `openbot://pair?url=<origin>&token=<token>&spki=<b64>[&relay=...]`
         * - Manual host/origin + [fallbackToken] (`https://100.64.x.x:port` or `192.168.x.x:port`)
         */
        fun parsePairingTarget(
            raw: String,
            fallbackToken: String? = null,
            fallbackSpkiPin: String? = null,
            fallbackCaSpkiPin: String? = null,
        ): PairingTarget {
            val trimmed = raw.trim()
            require(trimmed.isNotEmpty()) { "Pairing input cannot be empty" }

            val candidate = if ("://" !in trimmed) "https://$trimmed" else trimmed
            val uri = URI(candidate)

            if (uri.scheme.equals("openbot", ignoreCase = true)) {
                require(uri.host.equals("pair", ignoreCase = true)) { "Unsupported openbot URI host: ${uri.host}" }
                val query = parseParams(uri.rawQuery)
                val fragment = parseParams(uri.rawFragment)
                val originRaw = query["url"]?.trim().orEmpty()
                val originUri = parseOriginUri(originRaw)
                val token = (query["token"] ?: fallbackToken)?.trim().orEmpty()
                validatePairToken(token)
                val spki = PinnedTlsSupport.normalizePin(query["spki"] ?: query["spkiPin"] ?: fallbackSpkiPin)
                val caSpki = PinnedTlsSupport.normalizePin(query["ca_spki"] ?: query["caSpkiPin"] ?: fallbackCaSpkiPin)
                val relay = validateRelayUrl(query["relay"] ?: fragment["relay"])
                val role = PairingRole.fromWire(query["role"] ?: fragment["role"])
                return PairingTarget(
                    origin = formatOrigin(originUri),
                    host = originUri.host,
                    token = token,
                    spkiPin = spki,
                    caSpkiPin = caSpki,
                    relayUrl = relay,
                    role = role,
                )
            }

            val fragmentParams = parseParams(uri.rawFragment)
            val queryParams = parseParams(uri.rawQuery)
            val token = (fragmentParams["pair"] ?: fragmentParams["token"] ?: queryParams["pair"] ?: queryParams["token"] ?: fallbackToken)
                ?.trim().orEmpty()
            validatePairToken(token)
            val originUri = parseOriginUri("${uri.scheme}://${uri.rawAuthority}")
            val spki = PinnedTlsSupport.normalizePin(
                fragmentParams["spki"] ?: fragmentParams["spkiPin"] ?: queryParams["spki"] ?: queryParams["spkiPin"] ?: fallbackSpkiPin,
            )
            val caSpki = PinnedTlsSupport.normalizePin(
                fragmentParams["ca_spki"] ?: fragmentParams["caSpkiPin"] ?: queryParams["ca_spki"] ?: queryParams["caSpkiPin"] ?: fallbackCaSpkiPin,
            )
            val relay = validateRelayUrl(fragmentParams["relay"] ?: queryParams["relay"])
            val role = PairingRole.fromWire(fragmentParams["role"] ?: queryParams["role"])
            return PairingTarget(
                origin = formatOrigin(originUri),
                host = originUri.host,
                token = token,
                spkiPin = spki,
                caSpkiPin = caSpki,
                relayUrl = relay,
                role = role,
            )
        }

        private fun parseOriginUri(rawOrigin: String): URI {
            val uri = URI(rawOrigin.trim())
            val scheme = uri.scheme?.lowercase().orEmpty()
            require(scheme == "https" || scheme == "http") { "Unsupported scheme: $scheme" }
            val host = uri.host?.trim().orEmpty()
            require(host.isNotEmpty()) { "Host is required" }
            require(uri.userInfo == null) { "Credentials in URL are forbidden" }
            val isLoopback = host == "127.0.0.1" || host.equals("localhost", ignoreCase = true) || host == "::1"
            if (scheme == "http") {
                require(isLoopback) { "Plain HTTP pairing is only allowed for loopback; use HTTPS for LAN/Tailscale" }
            }
            // Note: private/mesh hosts (`LocalHosts.isPrivateOrMesh`) and HTTPS domains/relays are permitted.
            return uri
        }

        private fun formatOrigin(uri: URI): String {
            val scheme = uri.scheme.lowercase()
            val host = if (':' in uri.host && !uri.host.startsWith("[")) "[${uri.host}]" else uri.host
            val portPart = if (uri.port > 0) ":${uri.port}" else ""
            return "$scheme://$host$portPart"
        }

        private fun formatHostLabel(uri: URI): String {
            val host = uri.host ?: "Desktop"
            return if (uri.port > 0) "$host:${uri.port}" else host
        }

        private fun validatePairToken(token: String) {
            require(PAIR_TOKEN_REGEX.matches(token)) { "Invalid pairing token format" }
        }

        private fun validateRelayUrl(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val r = URI(trimmed)
            val scheme = r.scheme?.lowercase()
            require(scheme == "https" || scheme == "wss") { "Relay URL must be https or wss" }
            require(r.userInfo == null && !r.host.isNullOrBlank()) { "Invalid relay URL" }
            return r.toString()
        }

        private fun parseParams(raw: String?): Map<String, String> {
            if (raw.isNullOrBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (part in raw.split('&')) {
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val key = URLDecoder.decode(part.substring(0, eq), "UTF-8")
                val value = URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                out[key] = value
            }
            return out
        }

        private suspend fun Call.awaitString(): Pair<Int, String> =
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { cancel() }
                enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { res ->
                            val text = runCatching { res.body?.string().orEmpty() }.getOrDefault("")
                            if (cont.isActive) cont.resume(res.code to text)
                        }
                    }
                })
            }
    }
}
