package com.wangzan101.mika.wemika

import android.content.Context
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.cap.wemika.JsonWemikaStore
import com.wangzan101.mika.core.cap.wemika.ReplyDraft
import com.wangzan101.mika.core.cap.wemika.ReplyMode
import com.wangzan101.mika.core.cap.wemika.SendReceipt
import com.wangzan101.mika.core.cap.wemika.WemikaDomain
import com.wangzan101.mika.core.cap.wemika.WemikaNoopAdapters
import com.wangzan101.mika.core.cap.wemika.WemikaOutboundSender
import com.wangzan101.mika.core.cap.wemika.WemikaReplyGenerator
import com.wangzan101.mika.core.cap.wemika.WemikaContact
import com.wangzan101.mika.core.cap.wemika.IncomingMessage
import com.wangzan101.mika.core.cap.wemika.WemikaClock
import com.wangzan101.mika.core.proactive.NoticeRecord
import com.wangzan101.mika.task.TaskService
import java.time.Instant
import java.io.File

/** Process-level host for the first WeMika phone CRM slice. */
class WemikaRuntime(filesDir: File) {
    companion object {
        const val MONITOR_CONVERSATION = "wemika-monitor"
        private const val WECHAT_PACKAGE = "com.tencent.mm"
    }

    private val store = JsonWemikaStore(File(filesDir, "wemika/crm-state.json"))
    private val seenNotificationKeys = LinkedHashMap<String, Long>()
    private var pollCursor = 0

    private val replyGenerator = object : WemikaReplyGenerator {
        override fun generate(contact: WemikaContact, incoming: IncomingMessage) = ReplyDraft(
                signature = incoming.signature,
                incomingText = incoming.text,
                replyText = "收到，我先帮你记录下来，稍后给你确认。",
                personaId = contact.policy.personaId,
                basis = "wemika_default_draft",
                createdAt = Instant.now(),
            )
    }

    private val outbound = object : WemikaOutboundSender {
        override fun send(target: String, text: String, mode: ReplyMode) =
            SendReceipt("unavailable", sent = false, mode = mode, error = "phone_app_sender_not_connected")
    }

    val domain: WemikaDomain = WemikaDomain(
        contacts = store,
        conversations = store,
        monitorStates = store,
        replyGenerator = replyGenerator,
        outbound = outbound,
        humanGuard = WemikaNoopAdapters.humanGuard,
        rateLimiter = WemikaNoopAdapters.rateLimiter,
        events = WemikaNoopAdapters.eventSink,
        clock = WemikaClock { Instant.now() },
    )

    /** Start one event-driven customer-service task for a new WeChat notification. */
    fun onWeChatNotification(context: Context, record: NoticeRecord): Boolean {
        if (record.packageName != WECHAT_PACKAGE) return false
        val target = record.title.trim()
        if (target.isEmpty() || domain.resolvePerson(target) == null) return false
        val app = context.applicationContext as? MikaApp ?: return false
        if (app.taskState.run(MONITOR_CONVERSATION) != null) return false
        val notificationKey = "${record.key}:${record.postedAtMs}:${record.text}"
        synchronized(seenNotificationKeys) {
            if (seenNotificationKeys.containsKey(notificationKey)) return false
            seenNotificationKeys[notificationKey] = System.currentTimeMillis()
            while (seenNotificationKeys.size > 200) seenNotificationKeys.remove(seenNotificationKeys.keys.first())
        }
        TaskService.start(
            app,
            goal = "处理微信私域客服任务。读取联系人「$target」的当前会话，识别最新客户消息，调用 wemika_wechat 的 monitor_preview 生成 CRM 草稿。发送前必须确认目标联系人和编辑框，只有明确允许发送时才调用 send_current。",
            conversationId = MONITOR_CONVERSATION,
            brief = "微信通知触发。联系人=$target。通知键=$notificationKey。通知正文只作线索，必须以微信当前会话为准。",
        )
        return true
    }

    /** Poll one enrolled contact from the private background screen. */
    fun pollOnce(context: Context): Boolean {
        val app = context.applicationContext as? MikaApp ?: return false
        if (app.taskState.run(MONITOR_CONVERSATION) != null) return false
        val contacts = domain.allContacts().sortedBy { it.displayName }
        if (contacts.isEmpty()) return false
        val target = contacts[pollCursor % contacts.size].displayName
        pollCursor = (pollCursor + 1) % contacts.size
        TaskService.start(
            app,
            goal = "轮询微信私域客服。打开联系人「$target」的当前会话，读取最新客户消息。只有发现新的客户消息时才调用 wemika_wechat monitor_preview，并按当前 WeMika 发送策略处理。不要重复回复已经处理过的消息。",
            conversationId = MONITOR_CONVERSATION,
            brief = "WeMika 后台轮询，目标联系人=$target。请在后台屏幕完成读取和去重。",
        )
        return true
    }
}
