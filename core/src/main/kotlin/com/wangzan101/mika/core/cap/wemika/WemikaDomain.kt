package com.wangzan101.mika.core.cap.wemika

import java.time.Duration
import java.time.Instant

/**
 * Platform-neutral customer-service and CRM rules.
 *
 * The class deliberately knows nothing about Android, macOS, OCR, windows, or
 * transport protocols. Those concerns implement the ports in [WemikaPorts.kt].
 */
class WemikaDomain(
    private val contacts: WemikaContactStore,
    private val conversations: WemikaConversationStore,
    private val monitorStates: WemikaMonitorStateStore,
    private val replyGenerator: WemikaReplyGenerator,
    private val outbound: WemikaOutboundSender,
    private val humanGuard: WemikaHumanGuard = WemikaNoopAdapters.humanGuard,
    private val rateLimiter: WemikaRateLimiter = WemikaNoopAdapters.rateLimiter,
    private val events: WemikaEventSink = WemikaNoopAdapters.eventSink,
    private val clock: WemikaClock = WemikaNoopAdapters.clock,
) {
    @Synchronized
    fun enrollContact(
        target: String,
        stage: String = CrmStage.NEW_LEAD.wireValue,
        note: String = "",
        followUp: String? = null,
        dealValue: Double = 0.0,
        alias: String = "",
        tags: Set<String> = emptySet(),
        policy: ContactPolicy? = null,
    ): WemikaContact {
        val cleanTarget = target.trim()
        require(cleanTarget.isNotEmpty()) { "联系人名称不能为空" }
        validateNote(note)
        val now = clock.now()
        val existing = contacts.find(cleanTarget)
        val contact = WemikaContact(
            personId = existing?.personId ?: WemikaIds.personId(cleanTarget),
            displayName = existing?.displayName ?: cleanTarget,
            realName = existing?.realName.orEmpty(),
            stage = CrmStage.parse(stage),
            manualStageOverride = true,
            note = note,
            followUp = BeijingTime.parse(followUp),
            dealValue = dealValue,
            tags = existing.orEmpty().tags + tags,
            aliases = existing.orEmpty().aliases + alias.trim().takeIf(String::isNotBlank).orEmpty(),
            accounts = existing.orEmpty().accounts,
            policy = policy ?: existing?.policy ?: ContactPolicy(cleanTarget, alias = alias.trim()),
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
        )
        val saved = contacts.save(contact)
        events.append("crm_enrolled", saved.displayName, mapOf("stage" to saved.stage.wireValue))
        return saved
    }

    @Synchronized
    fun updateContact(
        target: String,
        stage: String,
        note: String,
        followUp: String? = null,
        dealValue: Double? = null,
    ): WemikaContact {
        validateNote(note)
        val current = contacts.find(target) ?: throw WemikaValidationException("未找到联系人档案: $target")
        val updated = current.copy(
            stage = CrmStage.parse(stage),
            manualStageOverride = true,
            note = note,
            followUp = BeijingTime.parse(followUp),
            dealValue = dealValue ?: current.dealValue,
            updatedAt = clock.now(),
        )
        val saved = contacts.save(updated)
        events.append("crm_updated", saved.displayName, mapOf("stage" to saved.stage.wireValue))
        return saved
    }

    fun resolvePerson(query: String): WemikaContact? = contacts.find(query)

    @Synchronized
    fun resolveChannelContact(account: CrmAccount): WemikaContact? =
        contacts.list().firstOrNull { it.channelAccount(account) != null }

    /** Records an observed inbound message or a delivered reply without generating or sending anything. */
    @Synchronized
    fun recordChannelMessage(account: CrmAccount, message: IncomingMessage): MessageInsertResult {
        require(account.channel.isNotBlank() && account.externalId.isNotBlank() && account.conversationId.isNotBlank()) {
            "Channel identity and conversation ID are required"
        }
        require(message.direction == MessageDirection.PEER || message.direction == MessageDirection.SELF) {
            "Channel history accepts only peer messages and delivered replies"
        }
        val contact = resolveChannelContact(account) ?: createChannelContact(account)
        val binding = checkNotNull(contact.channelAccount(account))
        return conversations.append(message.copy(target = contact.displayName, conversationId = binding.conversationId))
    }

    @Synchronized
    fun channelHistory(account: CrmAccount, limit: Int = 12): List<StoredMessage> {
        val binding = resolveChannelContact(account)?.channelAccount(account) ?: return emptyList()
        return conversations.list(binding.conversationId, limit).sortedBy { it.occurredAt }
    }

    private fun WemikaContact.channelAccount(account: CrmAccount): CrmAccount? = accounts.firstOrNull {
        it.channel == account.channel && it.externalId == account.externalId
    }

    private fun createChannelContact(account: CrmAccount): WemikaContact {
        val suggestedName = account.displayName.trim().ifBlank { "微信客服" }
        var displayName = suggestedName
        var suffix = 2
        while (contacts.find(displayName) != null) {
            displayName = "$suggestedName ($suffix)"
            suffix++
        }
        val now = clock.now()
        return contacts.save(WemikaContact(
            personId = WemikaIds.personId("channel:${account.channel}:${account.externalId}"),
            displayName = displayName,
            accounts = listOf(account),
            policy = ContactPolicy(displayName, scheduledEnabled = false, autoReplyEnabled = false),
            createdAt = now,
            updatedAt = now,
        ))
    }

    @Synchronized
    fun mergeAccounts(primaryTarget: String, secondaryTarget: String, alias: String = ""): MergeResult =
        contacts.merge(primaryTarget, secondaryTarget, alias).also {
            events.append("crm_accounts_merged", it.primary.displayName, mapOf("merged" to it.merged.toString()))
        }

    @Synchronized
    fun listReminders(now: Instant = clock.now()): ReminderSummary {
        val all = contacts.list().mapNotNull { contact ->
            val followUp = contact.followUp ?: return@mapNotNull null
            val due = !followUp.utc.isAfter(now)
            val overdue = if (due) Duration.between(followUp.utc, now).toMinutes().coerceAtLeast(0) else 0
            Reminder(contact, due, overdue)
        }.sortedWith(compareBy<Reminder> { it.contact.followUp?.utc }.thenBy { it.contact.displayName })
        return ReminderSummary(now, all.filter { it.due }, all.filterNot { it.due })
    }

    @Synchronized
    fun completeReminder(target: String): WemikaContact {
        val contact = contacts.find(target) ?: throw WemikaValidationException("未找到联系人档案: $target")
        val saved = contacts.save(contact.copy(followUp = null, updatedAt = clock.now()))
        events.append("crm_reminder_completed", saved.displayName)
        return saved
    }

    @Synchronized
    fun rescheduleReminder(target: String, followUp: String): WemikaContact {
        val contact = contacts.find(target) ?: throw WemikaValidationException("未找到联系人档案: $target")
        val parsed = BeijingTime.parse(followUp)
            ?: throw WemikaValidationException("改期必须提供有效的北京时间 YYYY-MM-DDTHH:MM")
        val saved = contacts.save(contact.copy(followUp = parsed, updatedAt = clock.now()))
        events.append("crm_reminder_rescheduled", saved.displayName, mapOf("followUp" to parsed.beijing))
        return saved
    }

    fun allContacts(): List<WemikaContact> = contacts.list()

    /** Analyze locally stored contact history and an optional normalized score supplied by the operator. */
    @Synchronized
    fun analyzeContact(
        target: String,
        messages: List<StoredMessage> = emptyList(),
        momentScore: Double? = null,
    ): WemikaAnalysis {
        val contact = contacts.find(target) ?: throw WemikaValidationException("未找到联系人档案: $target")
        val source = messages.ifEmpty { conversations.listForContact(contact) }
        return WemikaAnalytics(clock).analyze(contact, source, momentScore = momentScore)
    }

    @Synchronized
    fun takeover(target: String, reason: String = "manual_human_takeover"): MonitorCheckpoint {
        val current = state(target)
        val updated = current.copy(
            takenOver = true,
            takeoverReason = reason.ifBlank { "manual_human_takeover" },
            takeoverAt = clock.now(),
            updatedAt = clock.now(),
        )
        val saved = monitorStates.save(updated)
        events.append("takeover", target, mapOf("reason" to saved.takeoverReason))
        return saved
    }

    @Synchronized
    fun resume(target: String): MonitorCheckpoint {
        val current = state(target)
        val saved = monitorStates.save(current.copy(
            takenOver = false,
            takeoverReason = "",
            takeoverAt = null,
            updatedAt = clock.now(),
        ))
        events.append("resume", target)
        return saved
    }

    fun monitorState(target: String): MonitorCheckpoint = state(target)

    /** Commit a draft after the UI adapter has verified that the message was sent. */
    @Synchronized
    fun commitDraftAfterSend(target: String, replyText: String? = null): MonitorCheckpoint {
        val current = state(target)
        val draft = current.pendingDraft ?: throw WemikaValidationException("当前联系人没有待发送草稿")
        val text = replyText?.trim()?.takeIf { it.isNotEmpty() } ?: draft.replyText
        val saved = saveState(current.copy(
            lastProcessedPeerSig = draft.signature,
            lastProcessedPeerText = draft.incomingText,
            lastSeenPreview = draft.incomingText,
            lastOutboundText = text,
            recentOutboundTexts = (current.recentOutboundTexts + text).takeLast(10),
            pendingDraft = null,
            interruptedSend = null,
            lastRepliedAt = clock.now(),
            lastRateLimitReason = "",
            pendingGapRetry = false,
        ))
        events.append("auto_reply_sent", target)
        return saved
    }

    /**
     * Process one normalized inbound turn. The caller owns OCR/network polling
     * and supplies a complete [IncomingMessage].
     */
    @Synchronized
    fun processIncoming(
        message: IncomingMessage,
        autoReply: Boolean = true,
        mode: ReplyMode = ReplyMode.PREVIEW,
        replyTextOverride: String? = null,
    ): ProcessResult {
        val contact = contacts.find(message.target) ?: enrollContact(message.target)
        val current = state(contact.displayName)
        val inserted = conversations.append(message)
        if (!inserted.inserted) {
            val retryable = current.pendingGapRetry || current.interruptedSend?.signature == message.signature
            if (!retryable) return result(ProcessStatus.DUPLICATE, message, current, reason = "duplicate_message")
        }
        if (message.direction != MessageDirection.PEER) {
            val saved = saveState(current.copy(lastSeenPreview = message.text, updatedAt = clock.now()))
            return result(ProcessStatus.SKIPPED_SELF, message, saved, reason = "last_message_is_not_peer")
        }
        if (message.signature == current.lastProcessedPeerSig) {
            return result(ProcessStatus.DUPLICATE, message, current, reason = "already_processed_signature")
        }

        if (isHandoffRequest(message.text)) {
            return processHandoff(contact, message, current, autoReply, mode)
        }

        val draft = (replyTextOverride?.trim()?.takeIf { it.isNotEmpty() }?.let {
            ReplyDraft(
                signature = message.signature,
                incomingText = message.text,
                replyText = it,
                personaId = contact.policy.personaId,
                basis = "caller_override",
                createdAt = clock.now(),
            )
        } ?: replyGenerator.generate(contact, message)).copy(
            signature = message.signature,
            incomingText = message.text,
            createdAt = clock.now(),
        )
        if (current.takenOver) {
            val saved = saveState(current.copy(
                pendingDraft = draft,
                lastSeenPreview = message.text,
                updatedAt = clock.now(),
            ))
            events.append("takeover_draft_only", contact.displayName)
            return result(ProcessStatus.TAKEN_OVER_DRAFT, message, saved, draft, reason = "human_takeover")
        }
        if (!autoReply || mode != ReplyMode.LIVE) {
            val saved = saveState(current.copy(
                pendingDraft = draft,
                lastSeenPreview = message.text,
                updatedAt = clock.now(),
            ))
            events.append("preview_reply", contact.displayName)
            return result(ProcessStatus.PREVIEW_READY, message, saved, draft, reason = "preview_only")
        }
        return sendDraft(contact, message, current, draft)
    }

    private fun processHandoff(
        contact: WemikaContact,
        message: IncomingMessage,
        current: MonitorCheckpoint,
        autoReply: Boolean,
        mode: ReplyMode,
    ): ProcessResult {
        val draft = ReplyDraft(
            signature = message.signature,
            incomingText = message.text,
            replyText = "好的，已为您转接人工客服，请稍候；人工不在时您可以留言，看到会第一时间回复您。",
            personaId = contact.policy.personaId,
            basis = "customer_requested_human",
            createdAt = clock.now(),
        )
        val takeover = current.copy(
            takenOver = true,
            takeoverReason = "customer_requested_human",
            takeoverAt = clock.now(),
            pendingDraft = null,
            lastSeenPreview = message.text,
            updatedAt = clock.now(),
        )
        if (!autoReply || mode != ReplyMode.LIVE) {
            val saved = saveState(takeover.copy(pendingDraft = draft))
            events.append("handoff_requested", contact.displayName)
            return result(ProcessStatus.HANDOFF_PREVIEW, message, saved, draft, reason = "customer_requested_human")
        }
        return sendDraft(contact, message, takeover, draft, handoff = true)
    }

    private fun sendDraft(
        contact: WemikaContact,
        message: IncomingMessage,
        current: MonitorCheckpoint,
        draft: ReplyDraft,
        handoff: Boolean = false,
    ): ProcessResult {
        val guard = humanGuard.check()
        if (!guard.canOperate) {
            val interrupted = InterruptedSend(
                signature = message.signature,
                target = contact.displayName,
                incomingText = message.text,
                replyText = draft.replyText,
                reason = guard.reason.ifBlank { "human_guard" },
                updatedAt = clock.now(),
            )
            val saved = saveState(current.copy(pendingDraft = draft, interruptedSend = interrupted, updatedAt = clock.now()))
            events.append("human_active_paused", contact.displayName, mapOf("reason" to interrupted.reason))
            return result(ProcessStatus.PAUSED_HUMAN, message, saved, draft, reason = interrupted.reason)
        }
        val limit = rateLimiter.check(contact.displayName)
        if (!limit.allowed) {
            val gap = limit.reason.startsWith("contact_gap")
            val saved = saveState(current.copy(
                pendingDraft = if (gap) draft else null,
                lastRateLimitReason = limit.reason,
                pendingGapRetry = gap,
                updatedAt = clock.now(),
            ))
            events.append("auto_reply_rate_limited", contact.displayName, mapOf("reason" to limit.reason))
            return result(ProcessStatus.RATE_LIMITED, message, saved, draft, reason = limit.reason)
        }

        val receipt = outbound.send(contact.displayName, draft.replyText, ReplyMode.LIVE)
        if (!receipt.sent) {
            val interrupted = InterruptedSend(
                signature = message.signature,
                target = contact.displayName,
                incomingText = message.text,
                replyText = draft.replyText,
                reason = receipt.error.ifBlank { receipt.status },
                updatedAt = clock.now(),
            )
            val saved = saveState(current.copy(pendingDraft = draft, interruptedSend = interrupted, updatedAt = clock.now()))
            events.append("auto_reply_failed", contact.displayName, mapOf("status" to receipt.status))
            return result(ProcessStatus.SEND_FAILED, message, saved, draft, receipt, receipt.error)
        }

        rateLimiter.record(contact.displayName)
        val sent = saveState(current.copy(
            lastProcessedPeerSig = message.signature,
            lastProcessedPeerText = message.text,
            lastSeenPreview = message.text,
            lastOutboundText = draft.replyText,
            recentOutboundTexts = (current.recentOutboundTexts + draft.replyText).takeLast(10),
            takenOver = if (handoff) true else current.takenOver,
            pendingDraft = null,
            interruptedSend = null,
            lastRepliedAt = clock.now(),
            lastRateLimitReason = "",
            pendingGapRetry = false,
            updatedAt = clock.now(),
        ))
        events.append(if (handoff) "handoff_sent" else "auto_reply_sent", contact.displayName)
        return result(if (handoff) ProcessStatus.HANDOFF_SENT else ProcessStatus.SENT, message, sent, draft, receipt)
    }

    private fun state(target: String): MonitorCheckpoint =
        monitorStates.load(target) ?: MonitorCheckpoint(target = target)

    private fun saveState(checkpoint: MonitorCheckpoint): MonitorCheckpoint =
        monitorStates.save(checkpoint.copy(updatedAt = clock.now()))

    private fun result(
        status: ProcessStatus,
        message: IncomingMessage,
        checkpoint: MonitorCheckpoint,
        draft: ReplyDraft? = null,
        send: SendReceipt? = null,
        reason: String = "",
    ) = ProcessResult(status, message.target, message.signature, message.text, draft, send, checkpoint, reason)

    private fun validateNote(note: String) {
        if (note.length > 2_000) throw WemikaValidationException("备注必须为不超过 2000 字的文本")
    }

    private fun isHandoffRequest(text: String): Boolean {
        val clean = text.trim()
        if (clean.contains("人工成本")) return false
        return listOf("转人工", "找真人", "人工客服", "真人客服", "转接人工").any(clean::contains)
    }
}

private fun WemikaContact?.orEmpty(): WemikaContact = this ?: WemikaContact(
    personId = "",
    displayName = "",
    createdAt = Instant.EPOCH,
    updatedAt = Instant.EPOCH,
)
