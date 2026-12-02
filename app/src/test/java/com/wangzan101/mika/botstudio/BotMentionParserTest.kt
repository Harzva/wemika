package com.wangzan101.mika.botstudio

import com.wangzan101.mika.botstudio.ui.ActiveMention
import com.wangzan101.mika.botstudio.ui.BotMentionParser
import com.wangzan101.mika.core.personal.BotRosterEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BotMentionParserTest {

    private val roster = (1..45).map { idx ->
        val hostIdx = (idx - 1) / 15 + 1
        BotRosterEntry(
            id = "bot-$idx",
            name = when (idx) {
                1 -> "Jarvis"
                2 -> "GpuNode"
                else -> "Worker$idx"
            },
            hostId = "host-$hostIdx",
            hostLabel = "Host $hostIdx",
            kind = if (idx % 3 == 0) "codex" else "acp",
            status = if (idx % 5 == 0) "offline" else "online",
            isPrimary = idx == 1,
            isRemoteNode = hostIdx > 1,
            capabilities = listOf("tools"),
        )
    }

    @Test fun findsTrailingAndMidStringMentionsAndRejectsEmailAtSigns() {
        assertEquals(ActiveMention(0, 4, "jar"), BotMentionParser.findActiveMention("@jar", 4))
        assertEquals(ActiveMention(6, 10, "gpu"), BotMentionParser.findActiveMention("hello @gpu world", 10))
        assertEquals(ActiveMention(6, 7, ""), BotMentionParser.findActiveMention("hello @", 7))
        assertNull(BotMentionParser.findActiveMention("user@example.com", 16))
        assertNull(BotMentionParser.findActiveMention("hello @gpu ", 11))
    }

    @Test fun appliesMentionPreservingCursorMidStringAndTrailing() {
        val gpu = roster[1]
        val trailing = BotMentionParser.applyMention("run @gp", ActiveMention(4, 7, "gp"), gpu)
        assertEquals("run @GpuNode ", trailing.text)
        assertEquals("run @GpuNode ".length, trailing.cursor)

        val mid = BotMentionParser.applyMention("ask @gp to build", ActiveMention(4, 7, "gp"), gpu)
        assertEquals("ask @GpuNode to build", mid.text)
        assertEquals("ask @GpuNode ".length, mid.cursor)
    }

    @Test fun groups45BotsByHostWithPrimaryHostFirstAndSupportsFiltering() {
        val groups = BotMentionParser.groupBotsByHost(roster)
        assertEquals(3, groups.size)
        assertEquals(45, groups.sumOf { it.bots.size })
        assertEquals("host-1", groups.first().hostKey)
        assertEquals("Jarvis", groups.first().bots.first().name)

        val filtered = BotMentionParser.groupBotsByHost(roster, "gpunode")
        assertEquals(1, filtered.size)
        assertEquals(listOf("bot-2"), filtered.single().bots.map { it.id })
    }

    @Test fun resolveSendTargetDefersLeadingAtMentionToDesktop() {
        assertNull(BotMentionParser.resolveSendTarget("@GpuNode status", activeBotId = "bot-1"))
        assertEquals("bot-2", BotMentionParser.resolveSendTarget("run tests", activeBotId = "bot-2"))
    }

    @Test fun resolveSendTargetDisambiguatesDuplicateNamedBotsUsingActiveBotId() {
        val dupRoster = listOf(
            BotRosterEntry(id = "bot-1", name = "Jarvis", hostId = "h1", hostLabel = "Studio", isPrimary = true, status = "online"),
            BotRosterEntry(id = "bot-2", name = "Codex-Pro", hostId = "h1", hostLabel = "Studio", status = "online"),
            BotRosterEntry(id = "bot-3", name = "Codex-Pro", hostId = "h2", hostLabel = "Node 4090", isRemoteNode = true, status = "online"),
            BotRosterEntry(id = "bot-4", name = "Bot", hostId = "h2", hostLabel = "Node 4090", status = "online"),
            BotRosterEntry(id = "bot-5", name = "Bot 2", hostId = "h2", hostLabel = "Node 4090", status = "online"),
        )

        // Duplicate-named bot explicitly selected via @ autocomplete or drawer uses activeBotId
        assertEquals("bot-3", BotMentionParser.resolveSendTarget("@Codex-Pro run tests", "bot-3", dupRoster))
        assertEquals("bot-3", BotMentionParser.resolveSendTarget("@codex-pro: status", "bot-3", dupRoster))
        assertEquals("bot-3", BotMentionParser.resolveSendTarget("@CODEX-PRO", "bot-3", dupRoster))

        // Unselected duplicate-named @mention remains null so Desktop honestly reports 409 ambiguity
        assertNull(BotMentionParser.resolveSendTarget("@Codex-Pro run tests", "bot-1", dupRoster))

        // Unique @mention resolves to that bot even when activeBotId points elsewhere
        assertEquals("bot-1", BotMentionParser.resolveSendTarget("@Jarvis status", "bot-3", dupRoster))

        // Longest-match takes precedence over shorter prefix bot name
        assertEquals("bot-5", BotMentionParser.resolveSendTarget("@Bot 2 build", "bot-4", dupRoster))

        // Unknown @mention returns null rather than silently routing to activeBotId
        assertNull(BotMentionParser.resolveSendTarget("@UnknownBot hello", "bot-1", dupRoster))
    }

    @Test fun applyMentionAdvancesCursorPastSpaceWhenTextAlreadyMatches() {
        val jarvis = roster.first()
        val res = BotMentionParser.applyMention("ask @Jarvis to run", ActiveMention(4, 11, "Jarvis"), jarvis)
        assertEquals("ask @Jarvis to run", res.text)
        assertEquals(12, res.cursor)
    }
}
