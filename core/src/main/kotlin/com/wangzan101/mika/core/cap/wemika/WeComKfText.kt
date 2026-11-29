package com.wangzan101.mika.core.cap.wemika

import java.security.MessageDigest
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Maps one authenticated WeCom customer-service text message into the CRM. */
data class WeComKfText(val account: CrmAccount, val message: IncomingMessage) {
    companion object {
        const val CHANNEL = "wecom-kf"
        private const val CUSTOMER_ORIGIN = 3L
        private const val CLOCK_SKEW_SECONDS = 300L

        fun parse(
            payload: JsonObject,
            corpNamespace: String,
            openKfId: String,
            now: Instant = Instant.now(),
        ): WeComKfText? {
            if (corpNamespace.isBlank() || openKfId.isBlank() || payload.nonBlankString("open_kfid") != openKfId) return null
            if (payload.number("origin") != CUSTOMER_ORIGIN || payload.nonBlankString("msgtype") != "text") return null
            val customerId = payload.nonBlankString("external_userid") ?: return null
            val messageId = payload.nonBlankString("msgid") ?: return null
            val text = (payload["text"] as? JsonObject)?.nonBlankString("content") ?: return null
            val sentAt = payload.number("send_time")?.takeIf { it in 1L..(now.epochSecond + CLOCK_SKEW_SECONDS) }
                ?: return null

            val customerKey = digest(corpNamespace, openKfId, customerId)
            val conversationId = "$CHANNEL-$customerKey"
            val stableMessageId = "in-${digest(customerKey, messageId)}"
            val label = "微信客服客户 ${customerKey.take(8)}"
            return WeComKfText(
                account = CrmAccount(conversationId, CHANNEL, customerKey, conversationId, displayName = label),
                message = IncomingMessage(
                    target = label,
                    conversationId = conversationId,
                    messageId = stableMessageId,
                    text = text,
                    occurredAt = Instant.ofEpochSecond(sentAt),
                    source = CHANNEL,
                    timeMarker = stableMessageId,
                ),
            )
        }

        private fun JsonObject.nonBlankString(field: String): String? = (get(field) as? JsonPrimitive)
            ?.takeIf { it.isString && it.content.isNotBlank() }?.content

        private fun JsonObject.number(field: String): Long? = (get(field) as? JsonPrimitive)
            ?.takeUnless { it.isString }?.longOrNull

        private fun digest(vararg fields: String): String = MessageDigest.getInstance("SHA-256")
            .digest(fields.joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
