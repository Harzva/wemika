package com.wangzan101.mika.wemika

import com.wangzan101.mika.core.cap.wemika.WemikaContact
import com.wangzan101.mika.core.proactive.NoticeMessage
import com.wangzan101.mika.core.proactive.NoticeRecord
import com.wangzan101.mika.core.proactive.NoticeShapes
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WemikaNoticePreviewTest {
    private val posted = Instant.parse("2026-11-29T02:10:00Z")
    private val contact = WemikaContact("crm-1", "测试联系人", createdAt = posted, updatedAt = posted)
    private val notice = NoticeRecord(
        "test-key", WECHAT_NOTIFICATION_PACKAGE, posted.toEpochMilli(), contact.displayName,
        "[3条]测试联系人: 想了解方案",
    )

    @Test
    fun usesActualWeChatTitleAndBodyShapeAndStableIdentityAcrossPollAndCallback() {
        val shaped = NoticeShapes.apply(notice)
        val message = requireNotNull(WemikaNoticePreview.message(shaped, contact))
        assertEquals("想了解方案", message.text)
        assertEquals(posted, message.occurredAt)
        assertEquals(message.idempotencyKey, WemikaNoticePreview.message(shaped.copy(silent = true), contact)?.idempotencyKey)
        assertNotEquals(message.idempotencyKey, WemikaNoticePreview.message(
            shaped.copy(postedAtMs = shaped.postedAtMs + 1), contact,
        )?.idempotencyKey)
    }

    @Test
    fun skipsGroupSummaryUnverifiedAndHiddenContent() {
        val shaped = NoticeShapes.apply(notice)
        listOf(
            shaped.copy(packageName = "example.other"),
            shaped.copy(groupSummary = true),
            shaped.copy(group = true),
            shaped.copy(group = null),
            shaped.copy(titleIsSpeaker = true),
            shaped.copy(text = "你收到了一条新的微信消息"),
            shaped.copy(text = "New message"),
            shaped.copy(text = "[图片]"),
            shaped.copy(text = ""),
        ).forEach { assertNull(WemikaNoticePreview.message(it, contact)) }
    }

    @Test
    fun usesLatestNamedPeerMessageFromMessagingStyle() {
        val shaped = NoticeShapes.apply(notice).copy(
            conversation = true,
            messages = listOf(
                NoticeMessage(contact.displayName, "前一条", posted.toEpochMilli() - 100),
                NoticeMessage(contact.displayName, "新问题", posted.toEpochMilli() - 10),
            ),
        )
        assertEquals("新问题", WemikaNoticePreview.message(shaped, contact)?.text)
        assertEquals(posted, WemikaNoticePreview.message(shaped, contact)?.occurredAt)
        val selfLast = shaped.copy(messages = shaped.messages + NoticeMessage(null, "我方消息", posted.toEpochMilli()))
        assertNull(WemikaNoticePreview.message(selfLast, contact))
    }
}
