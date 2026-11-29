package com.wangzan101.mika.core.cap.wemika

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.execute
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonWemikaStoreTest {
    @Test
    fun channelHistorySurvivesReloadAndKeepsMergedAccountsSeparate() {
        val dir = Files.createTempDirectory("wemika-channel").toFile()
        try {
            val file = File(dir, "crm-state.json")
            val store = JsonWemikaStore(file)
            val now = Instant.parse("2026-11-16T02:00:00Z")
            val domain = historyDomain(store, now)
            val account = CrmAccount("acc-1", "wechat-ilink", "hash-1", "ilink-1", displayName = "测试客服")
            val otherAccount = account.copy(accountId = "acc-2", externalId = "hash-2", conversationId = "ilink-2")
            val local = domain.enrollContact(account.displayName)
            assertTrue(domain.channelHistory(account).isEmpty())

            fun turn(id: String, direction: MessageDirection, text: String, secondsAgo: Long) = IncomingMessage(
                target = "untrusted display name",
                conversationId = "volatile thread",
                messageId = id,
                direction = direction,
                text = text,
                occurredAt = now.minusSeconds(secondsAgo),
                source = account.channel,
                timeMarker = id,
            )

            val turns = listOf(
                turn("ilink-1:peer:m1", MessageDirection.PEER, "请发报价", 240),
                turn("ilink-1:self:r1", MessageDirection.SELF, "请告诉我所需数量。", 180),
                turn("ilink-1:peer:m2", MessageDirection.PEER, "请发报价", 60),
                turn("ilink-1:self:r2", MessageDirection.SELF, "收到，我来核对方案。", 0),
            )
            turns.forEach { assertTrue(domain.recordChannelMessage(account, it).inserted) }
            assertFalse(domain.recordChannelMessage(account, turns.first()).inserted)
            val primary = requireNotNull(domain.resolveChannelContact(account))
            assertNotEquals(local.personId, primary.personId)
            assertFalse(primary.policy.scheduledEnabled)
            assertFalse(primary.policy.autoReplyEnabled)
            assertTrue(domain.monitorState(primary.displayName).pendingDraft == null)

            val analysis = domain.analyzeContact(primary.displayName)
            assertEquals(4, analysis.messageCount)
            assertEquals(15, analysis.dimensions15.size)
            val latency = analysis.dimensions15.single { it.key == "rlatency" }
            assertEquals(0.5, latency.raw, 0.0001)
            assertEquals(3, latency.sampleSize)

            assertTrue(domain.recordChannelMessage(otherAccount, turn("ilink-2:peer:m1", MessageDirection.PEER, "其他会话", 0)).inserted)
            val other = requireNotNull(domain.resolveChannelContact(otherAccount))
            assertNotEquals(primary.personId, other.personId)
            domain.mergeAccounts(primary.displayName, other.displayName)

            val reloaded = historyDomain(JsonWemikaStore(file), now)
            val renamed = account.copy(displayName = "新展示名", conversationId = "new-volatile-thread")
            assertEquals(primary.personId, reloaded.resolveChannelContact(renamed)?.personId)
            assertEquals(primary.personId, reloaded.resolveChannelContact(otherAccount)?.personId)
            assertFalse(reloaded.recordChannelMessage(renamed, turns.first()).inserted)
            val history = reloaded.channelHistory(renamed)
            assertEquals(turns.map { it.messageId }, history.map { it.messageId })
            assertEquals(turns.map { it.occurredAt }, history.map { it.occurredAt })
            assertEquals(turns.map { it.text }, history.map { it.text })
            assertTrue(history.all { it.target == primary.displayName && it.conversationId == account.conversationId })
            assertEquals(turns.takeLast(2).map { it.messageId }, reloaded.channelHistory(renamed, limit = 2).map { it.messageId })
            assertEquals("其他会话", reloaded.channelHistory(otherAccount).single().text)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedMessagePersistenceIsRetriableWithoutReopeningStore() {
        val dir = Files.createTempDirectory("wemika-write-failure").toFile()
        try {
            val file = File(dir, "crm-state.json")
            val store = JsonWemikaStore(file)
            val message = IncomingMessage("测试客户", "wx-1", "m-1", text = "请发报价", occurredAt = Instant.EPOCH)
            val blockedTemp = File(dir, "${file.name}.tmp")
            assertTrue(blockedTemp.mkdir())
            assertThrows(IOException::class.java) { store.append(message) }
            assertTrue(store.list(message.conversationId).isEmpty())
            assertTrue(blockedTemp.delete())
            assertTrue(store.append(message).inserted)
            assertEquals("m-1", JsonWemikaStore(file).list(message.conversationId).single().messageId)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun historyDomain(store: JsonWemikaStore, now: Instant) = WemikaDomain(
        contacts = store,
        conversations = store,
        monitorStates = store,
        replyGenerator = object : WemikaReplyGenerator {
            override fun generate(contact: WemikaContact, incoming: IncomingMessage) = error("History recording generated a reply")
        },
        outbound = object : WemikaOutboundSender {
            override fun send(target: String, text: String, mode: ReplyMode) = error("History recording sent a reply")
        },
        clock = WemikaClock { now },
    )

    @Test
    fun crmAnalyzeReadsMergedHistoryAfterReloadAndReportsSuppliedMomentsScore() = runTest {
        val dir = Files.createTempDirectory("wemika-analysis").toFile()
        try {
            val file = File(dir, "crm-state.json")
            val store = JsonWemikaStore(file)
            val now = Instant.parse("2026-11-16T02:00:00Z")
            val primary = WemikaContact(
                personId = WemikaIds.personId("张总"),
                displayName = "张总",
                policy = ContactPolicy("张总", alias = "主账号"),
                createdAt = now,
                updatedAt = now,
            )
            store.save(primary)
            store.save(primary.copy(
                personId = WemikaIds.personId("张总小号"),
                displayName = "张总小号",
                policy = ContactPolicy("张总小号", alias = "历史名称"),
            ))
            store.append(IncomingMessage("历史名称", "wx-alt", "old", text = "你好", occurredAt = now.minus(8, ChronoUnit.DAYS)))
            store.append(IncomingMessage("张总", "wx-main", "self", MessageDirection.SELF, "我发您资料", now.minusSeconds(60)))
            store.append(IncomingMessage("张总小号", "wx-alt", "new", text = "我们有预算，方便电话沟通吗？", occurredAt = now))
            store.append(IncomingMessage("其他客户", "wx-other", "other", text = "其他联系人", occurredAt = now))
            store.merge("张总", "张总小号")

            val reloaded = JsonWemikaStore(file)
            val domain = WemikaDomain(
                contacts = reloaded,
                conversations = reloaded,
                monitorStates = reloaded,
                replyGenerator = object : WemikaReplyGenerator {
                    override fun generate(contact: WemikaContact, incoming: IncomingMessage) = error("crm_analyze generated a live reply")
                },
                outbound = object : WemikaOutboundSender {
                    override fun send(target: String, text: String, mode: ReplyMode) = error("crm_analyze sent a message")
                },
                clock = WemikaClock { now },
            )
            val dispatcher = toolDispatcher(FakeScreen(), wemikaDomain = domain)
            suspend fun analyze(momentScore: Double? = null): JsonObject = dispatcher.execute(Part.ToolCall(
                "analysis-$momentScore", "wemika_wechat", buildJsonObject {
                    put("action", "crm_analyze")
                    put("target", "历史名称")
                    momentScore?.let { put("momentScore", it) }
                }.toString(),
            )).content
            fun metric(analysis: JsonObject, key: String) = (analysis.getValue("dimensions15") as JsonArray)
                .map { it.jsonObject }.single { it["key"] == JsonPrimitive(key) }

            val default = analyze()
            assertEquals(JsonPrimitive(true), default["ok"])
            assertEquals(JsonPrimitive(3), default["messageCount"])
            assertEquals(JsonPrimitive(2), metric(default, "trend")["sampleSize"])
            assertEquals(JsonPrimitive(0), metric(default, "rlatency")["sampleSize"])
            assertEquals(JsonPrimitive(0), metric(default, "moments")["sampleSize"])
            assertEquals(JsonPrimitive(0.0), metric(default, "moments")["confidence"])

            val supplied = metric(analyze(0.8), "moments")
            assertEquals(JsonPrimitive(0.8), supplied["normalized"])
            assertEquals(JsonPrimitive(1), supplied["sampleSize"])
            assertEquals(JsonPrimitive(1), metric(analyze(0.0), "moments")["sampleSize"])
            assertEquals(JsonPrimitive(false), analyze(1.1)["ok"])

            val monitor = toolDispatcher(
                FakeScreen(),
                wemikaDomain = domain,
                runSpec = RunSpec(RunId("monitor-test"), "Preview an inbound message", WEMIKA_MONITOR_CONVERSATION),
            )
            val send = monitor.execute(Part.ToolCall(
                "monitor-send", "wemika_wechat",
                """{"action":"send_current","target":"张总","confirmSend":true}""",
            )).content
            assertEquals(JsonPrimitive("monitor_preview_only"), send["error"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun stateSurvivesReloadAndMessageIdempotencyIsPreserved() {
        val dir = Files.createTempDirectory("wemika-store").toFile()
        try {
            val file = File(dir, "crm-state.json")
            val first = JsonWemikaStore(file)
            val clock = Instant.parse("2026-11-16T02:00:00Z")
            val contact = WemikaContact(
                personId = WemikaIds.personId("张总"),
                displayName = "张总",
                stage = CrmStage.QUOTED,
                note = "预算评估中",
                createdAt = clock,
                updatedAt = clock,
            )
            first.save(contact)
            val message = IncomingMessage(
                target = "张总",
                conversationId = "wx-1",
                messageId = "m-1",
                text = "请发报价",
                occurredAt = clock,
                source = "test",
                timeMarker = "10:00",
            )
            assertTrue(first.append(message).inserted)
            assertTrue(!first.append(message).inserted)

            val second = JsonWemikaStore(file)
            assertEquals(CrmStage.QUOTED, second.find("张总")?.stage)
            assertEquals("预算评估中", second.find("张总")?.note)
            assertEquals(1, second.list("wx-1").size)
            assertNotNull(file.takeIf(File::isFile))
        } finally {
            dir.deleteRecursively()
        }
    }
}
