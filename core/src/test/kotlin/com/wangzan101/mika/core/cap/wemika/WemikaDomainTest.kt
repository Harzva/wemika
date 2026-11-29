package com.wangzan101.mika.core.cap.wemika

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class WemikaDomainTest {
    private val now = Instant.parse("2026-11-16T02:00:00Z")

    private class Sender : WemikaOutboundSender {
        val calls = mutableListOf<Pair<String, String>>()
        var next = SendReceipt("sent", sent = true, mode = ReplyMode.LIVE)

        override fun send(target: String, text: String, mode: ReplyMode): SendReceipt {
            calls += target to text
            return next.copy(mode = mode)
        }
    }

    private class Generator : WemikaReplyGenerator {
        override fun generate(contact: WemikaContact, incoming: IncomingMessage) = ReplyDraft(
            signature = incoming.signature,
            incomingText = incoming.text,
            replyText = "收到：${incoming.text}",
            personaId = contact.policy.personaId,
            basis = "test",
            createdAt = Instant.EPOCH,
        )
    }

    private class Guard(var allowed: Boolean = true) : WemikaHumanGuard {
        override fun check() = GuardVerdict(allowed, if (allowed) "" else "human_active")
    }

    private class Limiter(var verdict: RateLimitVerdict = RateLimitVerdict(true)) : WemikaRateLimiter {
        var records = 0
        override fun check(target: String) = verdict
        override fun record(target: String) {
            records++
        }
    }

    private fun domain(
        store: InMemoryWemikaStore = InMemoryWemikaStore(),
        sender: Sender = Sender(),
        guard: Guard = Guard(),
        limiter: Limiter = Limiter(),
    ): Pair<WemikaDomain, Sender> = WemikaDomain(
        contacts = store,
        conversations = store,
        monitorStates = store,
        replyGenerator = Generator(),
        outbound = sender,
        humanGuard = guard,
        rateLimiter = limiter,
        clock = WemikaClock { now },
    ) to sender

    @Test
    fun crmStagesAndBeijingRemindersAreValidatedAtomically() {
        val (domain, _) = domain()
        val contact = domain.enrollContact(
            target = "张总",
            stage = "已报价",
            note = "预算评估中",
            followUp = "2026-11-16 10:30",
            dealValue = 88_000.0,
        )
        assertEquals(CrmStage.QUOTED, contact.stage)
        assertEquals("2026-11-16T10:30", contact.followUp?.beijing)
        assertEquals(1, domain.listReminders(now).upcoming.size)

        try {
            domain.updateContact("张总", "不存在", "不应覆盖", "2026-11-16T11:00")
            throw AssertionError("invalid stage should fail")
        } catch (_: WemikaValidationException) {
            // expected
        }
        assertEquals(CrmStage.QUOTED, domain.resolvePerson("张总")?.stage)
        assertEquals("预算评估中", domain.resolvePerson("张总")?.note)

        val due = domain.listReminders(Instant.parse("2026-11-16T02:30:00Z"))
        assertEquals(1, due.due.size)
        assertEquals(0, due.due.single().overdueMinutes)
        domain.completeReminder("张总")
        assertTrue(domain.listReminders(now).due.isEmpty())
    }

    @Test
    fun messageSignatureMakesPreviewAndLiveProcessingIdempotent() {
        val (domain, sender) = domain()
        domain.enrollContact("测试客户")
        val message = IncomingMessage(
            target = "测试客户",
            conversationId = "wx-1",
            messageId = "m-1",
            text = "你好，请问方案多少钱？",
            occurredAt = now,
            timeMarker = "10:00",
        )
        val preview = domain.processIncoming(message, autoReply = true, mode = ReplyMode.PREVIEW)
        assertEquals(ProcessStatus.PREVIEW_READY, preview.status)
        assertNotNull(preview.checkpoint.pendingDraft)
        assertTrue(sender.calls.isEmpty())

        assertEquals(ProcessStatus.DUPLICATE, domain.processIncoming(message).status)

        val liveMessage = message.copy(messageId = "m-2", text = "继续发我看看", timeMarker = "10:01")
        val sent = domain.processIncoming(liveMessage, mode = ReplyMode.LIVE)
        assertEquals(ProcessStatus.SENT, sent.status)
        assertEquals(1, sender.calls.size)
        assertEquals(1, domain.processIncoming(liveMessage, mode = ReplyMode.LIVE).let { sender.calls.size })

        val self = liveMessage.copy(messageId = "m-self", direction = MessageDirection.SELF, text = "我方消息")
        assertEquals(ProcessStatus.SKIPPED_SELF, domain.processIncoming(self).status)
    }

    @Test
    fun customerHandoffSendsOneAckThenOnlyDraftsUntilResume() {
        val (domain, sender) = domain()
        domain.enrollContact("测试客户")
        val handoff = IncomingMessage("测试客户", "wx-1", "handoff", text = "请帮我转人工客服", occurredAt = now)
        val ack = domain.processIncoming(handoff, mode = ReplyMode.LIVE)
        assertEquals(ProcessStatus.HANDOFF_SENT, ack.status)
        assertTrue(ack.checkpoint.takenOver)
        assertEquals(1, sender.calls.size)

        val followUp = handoff.copy(messageId = "follow-up", text = "我还有一个问题")
        val draftOnly = domain.processIncoming(followUp, mode = ReplyMode.LIVE)
        assertEquals(ProcessStatus.TAKEN_OVER_DRAFT, draftOnly.status)
        assertNotNull(draftOnly.checkpoint.pendingDraft)
        assertEquals(1, sender.calls.size)

        domain.resume("测试客户")
        // The old inbound signature is consumed by append and cannot be sent twice.
        assertEquals(ProcessStatus.DUPLICATE, domain.processIncoming(followUp, mode = ReplyMode.LIVE).status)
    }

    @Test
    fun humanGuardPersistsInterruptedSendWithoutCallingSender() {
        val guard = Guard(allowed = false)
        val (domain, sender) = domain(guard = guard)
        domain.enrollContact("测试客户")
        val message = IncomingMessage("测试客户", "wx-1", "m-1", text = "在吗", occurredAt = now)
        val result = domain.processIncoming(message, mode = ReplyMode.LIVE)
        assertEquals(ProcessStatus.PAUSED_HUMAN, result.status)
        assertNotNull(result.checkpoint.interruptedSend)
        assertEquals(0, sender.calls.size)
    }

    @Test
    fun contactGapRateLimitKeepsDraftForRetryAndSuccessfulReceiptCommitsCheckpoint() {
        val limiter = Limiter(RateLimitVerdict(false, "contact_gap_30s"))
        val (domain, sender) = domain(limiter = limiter)
        domain.enrollContact("测试客户")
        val message = IncomingMessage("测试客户", "wx-1", "m-1", text = "请发报价", occurredAt = now)

        val limited = domain.processIncoming(message, mode = ReplyMode.LIVE)
        assertEquals(ProcessStatus.RATE_LIMITED, limited.status)
        assertTrue(limited.checkpoint.pendingGapRetry)
        assertEquals(0, sender.calls.size)

        limiter.verdict = RateLimitVerdict(true)
        val retried = domain.processIncoming(message, mode = ReplyMode.LIVE)
        assertEquals(ProcessStatus.SENT, retried.status)
        assertEquals(1, sender.calls.size)
        assertEquals(1, limiter.records)
        assertEquals(message.signature, retried.checkpoint.lastProcessedPeerSig)
        assertFalse(retried.checkpoint.pendingGapRetry)
    }

    @Test
    fun identityMergePreservesAliasesAndAccounts() {
        val store = InMemoryWemikaStore()
        val (domain, _) = domain(store = store)
        domain.enrollContact("测试客户", alias = "DemoContactVIP", tags = setOf("重点"))
        domain.enrollContact("测试客户小号", alias = "DemoContactAlt", tags = setOf("小号"))
        val merged = domain.mergeAccounts("测试客户", "DemoContactAlt", alias = "主账号")
        assertTrue(merged.merged)
        assertEquals("测试客户", domain.resolvePerson("DemoContactAlt")?.displayName)
        assertEquals(setOf("重点", "小号"), domain.resolvePerson("主账号")?.tags)
        assertFalse(domain.allContacts().any { it.displayName == "测试客户小号" })
    }
}
