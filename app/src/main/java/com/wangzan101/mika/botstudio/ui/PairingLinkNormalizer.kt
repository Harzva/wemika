package com.wangzan101.mika.botstudio.ui

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** Normalized result for incoming `openbot://pair`, `openbot://connect`, and `#pair=` links. */
sealed interface PairingLinkAction {
    data class Pair(
        val normalizedUri: String,
        val originHint: String? = null,
        val roleHint: String? = null,
    ) : PairingLinkAction
    data class ReconnectOnly(val rawUri: String, val originHint: String? = null) : PairingLinkAction
    data class PrefillManual(val originHint: String) : PairingLinkAction
}

enum class NetworkTransport { Lan, Tailscale, Unknown }

/**
 * Normalizes `openbot://connect?...` and `openbot://pair?...` / `https://.../phone/#pair=...`
 * without modifying protected [com.wangzan101.mika.botstudio.PairingStore].
 */
object PairingLinkNormalizer {

    fun parse(rawInput: String?): PairingLinkAction? {
        val raw = rawInput?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase().orEmpty()

        if (scheme == "openbot") {
            val host = uri.host?.lowercase().orEmpty()
            if (host != "pair" && host != "connect") return null
            val query = decodeParams(uri.rawQuery)
            val fragment = decodeParams(uri.rawFragment)
            val token = (query["token"] ?: query["pair"] ?: fragment["token"] ?: fragment["pair"])?.trim().orEmpty()
            val originHint = (query["url"] ?: query["origin"] ?: query["host"] ?: fragment["url"] ?: fragment["origin"])
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val roleHint = (query["role"] ?: fragment["role"])?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

            if (host == "pair") {
                val needsRewrite = token.isNotEmpty() && originHint != null && (
                    query["token"].isNullOrBlank() ||
                        query["url"].isNullOrBlank() ||
                        (query["role"].isNullOrBlank() && !fragment["role"].isNullOrBlank())
                )
                if (needsRewrite) {
                    val rewritten = buildPairUri(
                        origin = originHint,
                        token = token,
                        spki = query["spki"] ?: query["spkiPin"] ?: fragment["spki"] ?: fragment["spkiPin"],
                        caSpki = query["ca_spki"] ?: query["caSpkiPin"] ?: fragment["ca_spki"] ?: fragment["caSpkiPin"],
                        relay = query["relay"] ?: fragment["relay"],
                        role = roleHint,
                    )
                    return PairingLinkAction.Pair(rewritten, originHint, roleHint)
                }
                return PairingLinkAction.Pair(raw, originHint, roleHint)
            }

            // host == "connect"
            return if (token.isNotEmpty() && originHint != null) {
                val rewritten = buildPairUri(
                    origin = originHint,
                    token = token,
                    spki = query["spki"] ?: query["spkiPin"] ?: fragment["spki"] ?: fragment["spkiPin"],
                    caSpki = query["ca_spki"] ?: query["caSpkiPin"] ?: fragment["ca_spki"] ?: fragment["caSpkiPin"],
                    relay = query["relay"] ?: fragment["relay"],
                    role = roleHint,
                )
                PairingLinkAction.Pair(rewritten, originHint, roleHint)
            } else {
                PairingLinkAction.ReconnectOnly(raw, originHint)
            }
        }

        if (scheme == "https" || scheme == "http") {
            val fragment = decodeParams(uri.rawFragment)
            val query = decodeParams(uri.rawQuery)
            val hasPairToken = !fragment["pair"].isNullOrBlank() ||
                !fragment["token"].isNullOrBlank() ||
                !query["pair"].isNullOrBlank() ||
                !query["token"].isNullOrBlank()
            if (!hasPairToken) return null
            val originHint = runCatching {
                val h = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
                val portPart = if (uri.port > 0) ":${uri.port}" else ""
                "$scheme://$h$portPart"
            }.getOrNull()
            val roleHint = (fragment["role"] ?: query["role"])?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            return PairingLinkAction.Pair(raw, originHint, roleHint)
        }

        return null
    }

    /** Returns a [PairingLinkAction] for unpaired vs paired state when receiving a reconnect-only URI. */
    fun resolveForPairingState(rawInput: String?, isPaired: Boolean): PairingLinkAction? {
        val parsed = parse(rawInput) ?: return null
        if (parsed is PairingLinkAction.ReconnectOnly && !isPaired && !parsed.originHint.isNullOrBlank()) {
            return PairingLinkAction.PrefillManual(parsed.originHint)
        }
        return parsed
    }

    fun classifyOrigin(origin: String?, hostLabel: String? = null): NetworkTransport {
        val host = extractHost(origin) ?: extractHost(hostLabel) ?: return NetworkTransport.Unknown
        val lower = host.lowercase().trim('[', ']')
        if (lower.endsWith(".ts.net") || lower.startsWith("fd7a:115c:a1e0:")) {
            return NetworkTransport.Tailscale
        }
        if (isTailscaleCgnatIpv4(lower)) {
            return NetworkTransport.Tailscale
        }
        if (isLanOrLoopbackHost(lower)) {
            return NetworkTransport.Lan
        }
        return NetworkTransport.Unknown
    }

    internal fun buildPairUri(
        origin: String,
        token: String,
        spki: String? = null,
        caSpki: String? = null,
        relay: String? = null,
        role: String? = null,
    ): String {
        val params = buildList {
            add("url=${encode(origin)}")
            add("token=${encode(token)}")
            spki?.trim()?.takeIf { it.isNotEmpty() }?.let { add("spki=${encode(it)}") }
            caSpki?.trim()?.takeIf { it.isNotEmpty() }?.let { add("ca_spki=${encode(it)}") }
            relay?.trim()?.takeIf { it.isNotEmpty() }?.let { add("relay=${encode(it)}") }
            role?.trim()?.takeIf { it.isNotEmpty() }?.let { add("role=${encode(it)}") }
        }
        return "openbot://pair?${params.joinToString("&")}"
    }

    private fun extractHost(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(if ("://" in trimmed) trimmed else "https://$trimmed") }.getOrNull()
        return uri?.host?.takeIf { it.isNotBlank() }
    }

    private fun isTailscaleCgnatIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        return nums[0] == 100 && nums[1] in 64..127
    }

    private fun isLanOrLoopbackHost(host: String): Boolean {
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host.endsWith(".local")) return true
        val parts = host.split('.')
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        return nums[0] == 10 ||
            (nums[0] == 172 && nums[1] in 16..31) ||
            (nums[0] == 192 && nums[1] == 168) ||
            (nums[0] == 169 && nums[1] == 254)
    }

    private fun decodeParams(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (part in raw.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val key = runCatching { URLDecoder.decode(part.substring(0, eq), "UTF-8") }.getOrNull() ?: continue
            val value = runCatching { URLDecoder.decode(part.substring(eq + 1), "UTF-8") }.getOrNull().orEmpty()
            out[key] = value
        }
        return out
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
}
