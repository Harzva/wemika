package com.wangzan101.mika.wemika

import com.wangzan101.mika.core.cap.wemika.IncomingMessage
import com.wangzan101.mika.core.cap.wemika.WemikaContact
import com.wangzan101.mika.core.proactive.NoticeRecord
import java.security.MessageDigest
import java.time.Instant

internal const val WECHAT_NOTIFICATION_PACKAGE = "com.tencent.mm"

/** Converts verified private notification content to local CRM data, without opening an app. */
internal object WemikaNoticePreview {
    private val hidden = Regex(
        """^(?:(?:你有|您有|你收到(?:了)?|您收到(?:了)?|收到(?:了)?)?(?:一|\d+)?条?(?:新的?|未读)?(?:微信)?消息|\d+ new messages?|new messages?|you (?:have|received) (?:a )?new (?:wechat )?message)[。.!！\s]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val attachment = Regex("""^\[(?:图片|语音|视频|表情|文件|位置|链接)]$""")

    fun message(record: NoticeRecord, contact: WemikaContact): IncomingMessage? {
        if (record.packageName != WECHAT_NOTIFICATION_PACKAGE || record.group != false ||
            record.groupSummary || record.titleIsSpeaker || record.key.isBlank() || record.postedAtMs <= 0) return null
        val text = if (record.messages.isEmpty()) record.text else {
            val latest = record.messages.last()
            // MessagingStyle without a named sender can describe an outgoing message.
            if (latest.sender?.trim() != record.title.trim()) return null
            latest.text
        }
        val body = text.trim()
        if (body.isEmpty() || hidden.matches(body) || attachment.matches(body)) return null
        val postedAt = Instant.ofEpochMilli(record.postedAtMs)
        val id = MessageDigest.getInstance("SHA-256")
            .digest("${record.key}\u0000${record.postedAtMs}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val conversationId = contact.accounts.singleOrNull { it.channel == "wechat" }?.conversationId
            ?.ifBlank { null } ?: contact.personId
        return IncomingMessage(
            target = contact.displayName,
            conversationId = conversationId,
            messageId = id,
            text = body.take(4_000),
            occurredAt = postedAt,
            source = "wechat_notification",
            timeMarker = postedAt.toString(),
        )
    }
}
