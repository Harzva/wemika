package com.wangzan101.mika.wemika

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
import java.time.Instant
import java.io.File

/** Process-level host for the first WeMika phone CRM slice. */
class WemikaRuntime(filesDir: File) {
    private val store = JsonWemikaStore(File(filesDir, "wemika/crm-state.json"))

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
}
