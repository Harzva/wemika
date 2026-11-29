package com.wangzan101.mika.wechat

import android.util.Log
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.agent.AttachmentLines
import com.wangzan101.mika.core.cap.wechat.WechatAccount
import com.wangzan101.mika.core.cap.wemika.CrmAccount
import com.wangzan101.mika.core.cap.wemika.IncomingMessage
import com.wangzan101.mika.core.cap.wemika.MessageDirection
import com.wangzan101.mika.core.learn.memory.SensitiveFilter
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.DeliveryState
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.settings.modelFor
import java.security.MessageDigest
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** The paired ClawBot's opt-in, text-only support route. The regular agent never sees these requests. */
internal class WechatCustomerService(
    private val app: MikaApp,
    private val channel: WechatChannel,
    private val store: WechatStore,
) {
    suspend fun handle(request: PendingWechatMessage, binding: WechatAccount) {
        val peer = request.peer
        val crmAccount = accountFor(binding)
        val key = digest(crmAccount.externalId, request.messageId)
        val deliveryId = "$DELIVERY_PREFIX$key"
        val existing = app.outbox.get(deliveryId)
        if (!allowed(request, binding) && existing?.state != DeliveryState.Delivered) {
            store.acknowledge(request.messageId, binding)
            return
        }
        val domain = app.wemika.domain
        val words = AttachmentLines.parse(request.text).words
        val sensitive = SensitiveFilter.hit(words) != null
        val text = words.take(MAX_TEXT)
        val recordable = text.isNotBlank() && !sensitive
        val now = System.currentTimeMillis()
        if (recordable) {
            val receivedAt = request.receivedAtMs.takeIf { it in 1L..now } ?: now
            domain.recordChannelMessage(crmAccount, IncomingMessage(
                target = crmAccount.displayName, conversationId = crmAccount.conversationId,
                messageId = "in-$key", text = text, occurredAt = Instant.ofEpochMilli(receivedAt),
                source = SOURCE, timeMarker = "in-$key",
            ))
        }

        val delivery = (existing?.delivery as? Delivery.Result) ?: Delivery.Result(
            deliveryId, peer.threadId, when {
                sensitive -> "请不要在客服聊天里发送验证码、密码或支付信息。请只描述您需要的服务。"
                !recordable -> "当前客服支持文字咨询。请用文字描述您需要的服务。"
                else -> reply(crmAccount) { allowed(request, binding) }
            }, title = "WeMika ClawBot 客服",
        )
        // Reuse the durable payload on replay, including when the first network outcome was uncertain.
        val receipt = when {
            existing?.state == DeliveryState.Delivered -> existing
            !allowed(request, binding) || (existing != null && existing.peer != peer) -> null
            else -> app.outbox.deliver(channel, peer, delivery)
        }
        if (recordable && receipt?.state == DeliveryState.Delivered) {
            domain.recordChannelMessage(crmAccount, IncomingMessage(
                target = crmAccount.displayName, conversationId = crmAccount.conversationId,
                messageId = "out-$key", direction = MessageDirection.SELF, text = delivery.text,
                occurredAt = Instant.now(), source = SOURCE, timeMarker = "out-$key",
            ))
        }
        store.acknowledge(request.messageId, binding)
        Log.i("MikaWechat", "ClawBot support reply ${receipt?.state} CRM=$recordable")
    }

    private fun allowed(request: PendingWechatMessage, binding: WechatAccount) =
        store.customerService.value && store.accepts(request.peer, binding) && !MikaPause.get(app).paused()

    private suspend fun reply(account: CrmAccount, allowed: () -> Boolean): String {
        val history = app.wemika.domain.channelHistory(account).map {
            val customer = it.direction == MessageDirection.PEER
            Message(if (customer) Role.User else Role.Assistant, listOf(Part.Text(it.text)),
                if (customer) Author.User else Author.Mika)
        }
        return try {
            withTimeoutOrNull(30_000) {
                if (!allowed()) return@withTimeoutOrNull null
                val model = app.providers.modelFor(ModelRole.Main, ModelSession(account.conversationId))
                    ?: return@withTimeoutOrNull null
                model.complete(PROMPT, history, emptyList()).parts.filterIsInstance<Part.Text>()
                    .joinToString("") { it.text }.trim().take(MAX_TEXT)
                    .takeIf { it.isNotBlank() && SensitiveFilter.hit(it) == null }
            } ?: FALLBACK
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            FALLBACK
        }
    }

    companion object {
        const val DELIVERY_PREFIX = "wemika-clawbot:"
        private const val MAX_TEXT = 4_000
        private const val SOURCE = "wechat_ilink"
        private const val FALLBACK = "您好，已收到您的咨询。请告诉我您想了解的服务、预计日期和预算，我可以继续帮您梳理需求。"
        private const val PROMPT = """你是 WeMika 的文字客服。用客户的语言简洁回答，必要时询问一两个能推动咨询的问题。只依据对话里已经提供的信息。若价格、档期或服务细节未知，说明需要确认，不能编造报价、可用档期、促销、预订或人工转接结果。不要请求密码、验证码或付款信息。只输出给客户看的回复正文。"""

        fun accountFor(binding: WechatAccount): CrmAccount {
            val id = digest(binding.botId, binding.ownerId)
            val conversation = "clawbot-$id"
            return CrmAccount(conversation, "wechat-ilink", id, conversation,
                displayName = "ClawBot ${id.take(8).uppercase()}")
        }

        private fun digest(left: String, right: String): String = MessageDigest.getInstance("SHA-256")
            .digest("${left.length}:$left$right".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
