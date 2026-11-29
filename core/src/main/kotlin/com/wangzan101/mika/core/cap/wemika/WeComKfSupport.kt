package com.wangzan101.mika.core.cap.wemika

import com.wangzan101.mika.core.learn.memory.SensitiveFilter
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.DeliveryState
import com.wangzan101.mika.core.run.Outbox
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Handles messages already authenticated and scoped by a WeCom callback bridge. */
class WeComKfSupport(
    private val domain: WemikaDomain,
    private val outbox: Outbox,
    private val transport: Channel,
    private val reply: suspend (List<StoredMessage>) -> String,
    private val clock: WemikaClock = WemikaNoopAdapters.clock,
) {
    private val lock = Mutex()

    init { require(transport.id == WeComKfText.CHANNEL) }

    /** With manual handling active, keep the inquiry in CRM for the operator. */
    suspend fun accept(input: WeComKfText, autoReplyAllowed: Boolean): DeliveryState? = lock.withLock {
        val account = input.account
        val incoming = input.message
        require(account.channel == WeComKfText.CHANNEL && incoming.source == account.channel)
        val messageId = requireNotNull(incoming.messageId)
        if (SensitiveFilter.hit(incoming.text) != null) return@withLock null

        domain.recordChannelMessage(account, incoming)
        val peer = ChannelPeer(transport.id, account.externalId, account.conversationId)
        val id = "wecom-kf:reply:$messageId"
        val old = outbox.get(id)
        // Eligibility is verified by the authenticated worker for each inbound turn and at send time.
        if (!autoReplyAllowed && old?.state != DeliveryState.Delivered) return@withLock null
        val delivery = old?.delivery as? Delivery.Result ?: run {
            val words = reply(domain.channelHistory(account)).trim().withinReplyLimit()
            if (words.isBlank() || SensitiveFilter.hit(words) != null) return@withLock null
            Delivery.Result(id, peer.threadId, words, title = "微信客服")
        }
        val receipt = outbox.deliver(transport, peer, delivery)
        if (receipt.state == DeliveryState.Delivered) {
            val replyId = "out-$messageId"
            domain.recordChannelMessage(account, incoming.copy(
                messageId = replyId, direction = MessageDirection.SELF,
                text = delivery.text, occurredAt = clock.now(), timeMarker = replyId,
            ))
        }
        receipt.state
    }

    private fun String.withinReplyLimit(): String {
        val bytes = toByteArray(Charsets.UTF_8)
        if (bytes.size <= 2_048) return this
        var end = 2_048
        while (bytes[end].toInt() and 0xc0 == 0x80) end--
        return bytes.decodeToString(endIndex = end)
    }
}
