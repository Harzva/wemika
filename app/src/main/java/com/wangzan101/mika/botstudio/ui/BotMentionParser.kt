package com.wangzan101.mika.botstudio.ui

import com.wangzan101.mika.core.personal.BotRosterEntry

/** Active `@query` mention token located immediately before the composer cursor. */
data class ActiveMention(
    val startIndex: Int,
    val endIndex: Int,
    val query: String,
)

/** Result of replacing [ActiveMention] with `@BotName `. */
data class MentionReplacement(
    val text: String,
    val cursor: Int,
)

/** Host group for the 45-Bot roster drawer. */
data class HostBotGroup(
    val hostKey: String,
    val hostLabel: String,
    val bots: List<BotRosterEntry>,
)

/**
 * Pure-Kotlin `@Bot` mention parser, autocomplete filter, and host-grouped 45-Bot roster helper.
 */
object BotMentionParser {

    fun findActiveMention(text: String, cursor: Int = text.length): ActiveMention? {
        val safeCursor = cursor.coerceIn(0, text.length)
        var i = safeCursor - 1
        while (i >= 0) {
            val ch = text[i]
            if (ch == '@') {
                val boundaryOk = i == 0 || text[i - 1].isWhitespace()
                if (!boundaryOk) return null
                val query = text.substring(i + 1, safeCursor)
                return ActiveMention(startIndex = i, endIndex = safeCursor, query = query)
            }
            if (ch.isWhitespace()) return null
            i--
        }
        return null
    }

    fun filterBots(bots: List<BotRosterEntry>, query: String, limit: Int = 8): List<BotRosterEntry> {
        if (bots.isEmpty()) return emptyList()
        val clean = query.trim().lowercase()
        val matched = if (clean.isEmpty()) {
            bots
        } else {
            bots.filter { bot ->
                bot.name.lowercase().contains(clean) ||
                    bot.id.lowercase().contains(clean) ||
                    bot.hostLabel.lowercase().contains(clean) ||
                    bot.kind.lowercase().contains(clean)
            }
        }
        return matched.sortedWith(
            compareByDescending<BotRosterEntry> {
                clean.isNotEmpty() && it.name.lowercase().startsWith(clean)
            }.thenByDescending {
                it.status.equals("online", ignoreCase = true)
            }.thenByDescending {
                it.isPrimary
            }.thenBy {
                it.name.lowercase()
            },
        ).take(limit.coerceAtLeast(1))
    }

    fun applyMention(text: String, mention: ActiveMention, bot: BotRosterEntry): MentionReplacement {
        val token = "@${bot.name}"
        val before = text.substring(0, mention.startIndex)
        val after = text.substring(mention.endIndex)
        val insertSpace = if (after.startsWith(" ") || after.startsWith("\n") || after.startsWith("\t")) "" else " "
        val replaced = before + token + insertSpace + after
        val cursorOffsetAfterToken = when {
            insertSpace.isNotEmpty() -> insertSpace.length
            after.startsWith(" ") -> 1
            else -> 0
        }
        val cursor = before.length + token.length + cursorOffsetAfterToken
        return MentionReplacement(text = replaced, cursor = cursor)
    }

    /**
     * Resolves the explicit `targetBotId` for `chat.send`:
     * - If [text] does not start with `@`, routes to [activeBotId].
     * - If [text] starts with `@`, matches the leading `@mention` against [bots] using the same
     *   boundary and longest-match rules as Desktop `mobile-web-host.js`:
     *   - If [activeBotId] matches the leading mention (disambiguating duplicate-named bots across hosts),
     *     returns [activeBotId].
     *   - Else if exactly one bot matches, returns that bot's id.
     *   - Otherwise returns `null` so Desktop handles or reports ambiguity (`MOBILE_BOT_AMBIGUOUS`) honestly.
     */
    fun resolveSendTarget(
        text: String,
        activeBotId: String?,
        bots: List<BotRosterEntry> = emptyList(),
    ): String? {
        val trimmed = text.trimStart()
        if (!trimmed.startsWith("@")) return activeBotId
        if (bots.isEmpty()) return null
        val afterAt = trimmed.substring(1)
        val matches = findLeadingMentionMatches(afterAt, bots)
        if (matches.isEmpty()) return null
        if (activeBotId != null && matches.any { it.id == activeBotId }) {
            return activeBotId
        }
        return matches.singleOrNull()?.id
    }

    private fun findLeadingMentionMatches(afterAt: String, bots: List<BotRosterEntry>): List<BotRosterEntry> {
        var maxLen = 0
        val matched = LinkedHashMap<String, BotRosterEntry>()
        for (bot in bots) {
            if (bot.id.isBlank()) continue
            val name = bot.name.trim()
            val candidates = buildList {
                if (name.isNotEmpty()) add(name to true)
                add(bot.id to false)
            }
            for ((token, caseInsensitive) in candidates) {
                if (afterAt.length < token.length) continue
                val head = afterAt.substring(0, token.length)
                val equals = if (caseInsensitive) head.equals(token, ignoreCase = true) else head == token
                if (!equals) continue
                val nextChar = afterAt.getOrNull(token.length)
                if (!isMentionBoundary(nextChar)) continue
                if (token.length > maxLen) {
                    maxLen = token.length
                    matched.clear()
                    matched[bot.id] = bot
                } else if (token.length == maxLen) {
                    matched[bot.id] = bot
                }
            }
        }
        return matched.values.toList()
    }

    private fun isMentionBoundary(ch: Char?): Boolean =
        ch == null || ch.isWhitespace() || ch == ':' || ch == '：' || ch == ',' || ch == '，'

    fun groupBotsByHost(bots: List<BotRosterEntry>, filterQuery: String = ""): List<HostBotGroup> {
        val q = filterQuery.trim().lowercase()
        val filtered = if (q.isEmpty()) {
            bots
        } else {
            bots.filter { bot ->
                bot.name.lowercase().contains(q) ||
                    bot.id.lowercase().contains(q) ||
                    bot.hostLabel.lowercase().contains(q) ||
                    bot.hostId.lowercase().contains(q) ||
                    bot.kind.lowercase().contains(q) ||
                    bot.capabilities.any { cap -> cap.lowercase().contains(q) }
            }
        }
        if (filtered.isEmpty()) return emptyList()
        return filtered
            .groupBy { it.hostId.ifBlank { it.hostLabel.ifBlank { "desktop" } } }
            .entries
            .map { (hostKey, entries) ->
                val label = entries.firstNotNullOfOrNull { it.hostLabel.takeIf(String::isNotBlank) } ?: hostKey
                val sortedBots = entries.sortedWith(
                    compareByDescending<BotRosterEntry> { it.isPrimary }
                        .thenByDescending { it.status.equals("online", ignoreCase = true) }
                        .thenBy { it.name.lowercase() },
                )
                HostBotGroup(hostKey = hostKey, hostLabel = label, bots = sortedBots)
            }
            .sortedWith(
                compareByDescending<HostBotGroup> { group -> group.bots.any { it.isPrimary } }
                    .thenBy { group -> group.hostLabel.lowercase() },
            )
    }
}
