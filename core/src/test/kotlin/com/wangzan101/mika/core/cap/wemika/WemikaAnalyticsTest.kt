package com.wangzan101.mika.core.cap.wemika

import java.time.Instant
import java.time.temporal.ChronoUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WemikaAnalyticsTest {
    private val now = Instant.parse("2026-11-16T02:00:00Z")

    @Test
    fun computesAllFifteenDimensionsAndSalesFormulas() {
        val contact = WemikaContact(
            personId = "person_1",
            displayName = "张总",
            dealValue = 100_000.0,
            createdAt = now,
            updatedAt = now,
        )
        val messages = listOf(
            message("m1", MessageDirection.PEER, "我们预算 10 万，想尽快看方案", now.minusSeconds(3600)),
            message("m2", MessageDirection.SELF, "可以，我整理报价和交付节点", now.minusSeconds(3300)),
            message("m3", MessageDirection.PEER, "方便电话沟通吗？老板也会参加", now.minusSeconds(1800)),
            message("m4", MessageDirection.SELF, "好的，明天会议确认", now.minusSeconds(1500)),
        )
        val result = WemikaAnalytics(WemikaClock { now }).analyze(contact, messages)
        assertEquals(15, result.dimensions15.size)
        assertTrue(result.dimensions15.any { it.key == "signal_flags_score" && it.normalized > 0.0 })
        assertTrue(result.formulas.bq >= 0.0)
        assertTrue(result.formulas.expectedDealValue > 0.0)
        assertTrue(result.drafts.size == 3)
    }

    @Test
    fun manualStageOverrideWinsOverInference() {
        val contact = WemikaContact(
            personId = "person_1",
            displayName = "张总",
            stage = CrmStage.PAUSED,
            manualStageOverride = true,
            createdAt = now,
            updatedAt = now,
        )
        val result = WemikaAnalytics(WemikaClock { now }).analyze(contact, emptyList())
        assertEquals(CrmStage.PAUSED, result.inferredStage)
    }

    @Test
    fun trendComparesTheSameScoringAgainstStoredHistorySevenDaysAgo() {
        val contact = WemikaContact(
            personId = "person_1",
            displayName = "张总",
            createdAt = now,
            updatedAt = now,
        )
        val priorDate = now.minus(7, ChronoUnit.DAYS)
        val oldMessage = message("old", MessageDirection.PEER, "你好", priorDate)
        val newMessage = message("new", MessageDirection.PEER, "我们有预算，想了解一下方案详情？", now)
        val analyzer = WemikaAnalytics(WemikaClock { now })
        val result = analyzer.analyze(contact, listOf(oldMessage, newMessage))
        val prior = analyzer.analyze(contact, listOf(oldMessage, newMessage), now = priorDate)
        val trend = result.dimensions15.single { it.key == "trend" }
        assertEquals(1, prior.messageCount)
        assertEquals(result.baseScore - prior.baseScore, trend.raw, 0.0002)
        assertEquals(2, trend.sampleSize)
        assertEquals(0, prior.dimensions15.single { it.key == "trend" }.sampleSize)
        assertEquals(trend.raw, analyzer.analyze(contact, listOf(oldMessage, newMessage), momentScore = 0.8)
            .dimensions15.single { it.key == "trend" }.raw, 0.0001)
    }

    private fun message(id: String, direction: MessageDirection, text: String, at: Instant) = StoredMessage(
        messageId = id,
        conversationId = "wx-1",
        target = "张总",
        direction = direction,
        text = text,
        occurredAt = at,
        source = "test",
        signature = id,
        idempotencyKey = id,
    )
}
