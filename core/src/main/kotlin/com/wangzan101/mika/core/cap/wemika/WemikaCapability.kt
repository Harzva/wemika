package com.wangzan101.mika.core.cap.wemika

import com.wangzan101.mika.core.capability.Capability
import com.wangzan101.mika.core.capability.CapabilityKey
import com.wangzan101.mika.core.capability.CapabilityStatus
import com.wangzan101.mika.core.capability.PromptEnv
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.bool
import com.wangzan101.mika.core.tool.num
import com.wangzan101.mika.core.tool.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.time.Instant

/** WeMika's platform-neutral CRM and guarded WeChat monitor tools. */
internal class WemikaCapability(private val domain: WemikaDomain) : Capability {
    override val id: String = WEMIKA
    override fun status(): CapabilityStatus = CapabilityStatus.Available
    override fun tools(): List<AgentTool> = wemikaTools
    override fun sections(env: PromptEnv): List<String> =
        if (env.isOpen(id) && wemikaTools.any { it.name in env.offered }) listOf(Prompts.capability("wemika_wechat")) else emptyList()

    override fun onTaskStart(ctx: ToolContext) { ctx[KEY] = domain }

    companion object {
        const val WEMIKA = "wemika"
        val KEY = CapabilityKey<WemikaDomain>(WEMIKA)
    }
}

internal val wemikaTools: List<AgentTool> = listOf(WemikaWechatTool())

private class WemikaWechatTool : AgentTool {
    override val capability = WemikaCapability.WEMIKA
    override val verb = Verb.WemikaWechat
    override val risk = Risk.Write
    override val composite = true
    override val logged = true
    override val def = ToolDef(
        "wemika_wechat",
        Prompts.tool("wemika_wechat"),
        mapOf(
            "action" to str(
                "CRM or monitor action.",
                listOf("crm_overview", "crm_enroll", "crm_update", "crm_analyze", "crm_reminders", "crm_complete_reminder", "crm_reschedule", "crm_merge", "takeover", "resume", "monitor_preview", "send_current"),
            ),
            "target" to str("WeChat contact display name, remark, or alias."),
            "secondaryTarget" to str("Secondary contact to merge into target."),
            "stage" to str("CRM stage, such as 新线索, 沟通中, 已报价, or 已成交."),
            "note" to str("CRM note, at most 2000 characters."),
            "followUp" to str("Beijing time in YYYY-MM-DDTHH:MM format."),
            "dealValue" to num("Expected deal value."),
            "momentScore" to num("Optional normalized WeChat Moments interaction score explicitly supplied by the operator for crm_analyze.", min = 0.0, max = 1.0),
            "alias" to str("Optional contact alias."),
            "incomingText" to str("Latest inbound message text for monitor_preview."),
            "replyText" to str("Reply draft supplied by the model for monitor_preview."),
            "confirmSend" to bool("send_current requires true after the operator has approved the visible draft."),
            "messageId" to str("Stable channel message id when available."),
            "conversationId" to str("Stable WeChat conversation id when available."),
            "timeMarker" to str("Visible WeChat time marker used for deduplication."),
            "precedingSelfText" to str("Immediately preceding self message, if visible."),
            "reason" to str("Reason for takeover or resume."),
        ),
        listOf("action"),
    )

    override fun available(ctx: ToolContext) = ctx[WemikaCapability.KEY] != null

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val domain = ctx[WemikaCapability.KEY]
            ?: return ToolExecution(failed("wemika_unavailable"))
        return try {
            val action = a.str("action")!!
            val automaticMonitor = ctx.config.runSpec?.threadId == WEMIKA_MONITOR_CONVERSATION
            if (automaticMonitor && action != "monitor_preview") {
                return ToolExecution(failed("monitor_preview_only"))
            }
            when (action) {
                "crm_overview" -> overview(domain)
                "crm_enroll" -> {
                    val target = a.str("target", max = 200) ?: throw IllegalArgumentException("target required")
                    val c = domain.enrollContact(
                        target = target,
                        stage = a.str("stage", max = 40) ?: CrmStage.NEW_LEAD.wireValue,
                        note = a.str("note", max = 2_000).orEmpty(),
                        followUp = a.str("followUp", max = 32),
                        dealValue = a.number("dealValue") ?: 0.0,
                        alias = a.str("alias", max = 200).orEmpty(),
                    )
                    contact(c)
                }
                "crm_update" -> {
                    val c = domain.updateContact(
                        target = a.str("target", max = 200) ?: throw IllegalArgumentException("target required"),
                        stage = a.str("stage", max = 40) ?: throw IllegalArgumentException("stage required"),
                        note = a.str("note", max = 2_000).orEmpty(),
                        followUp = a.str("followUp", max = 32),
                        dealValue = a.number("dealValue"),
                    )
                    contact(c)
                }
                "crm_reminders" -> reminders(domain)
                "crm_analyze" -> {
                    val target = a.str("target", max = 200) ?: throw IllegalArgumentException("target required")
                    analysis(domain.analyzeContact(target, momentScore = a.number("momentScore")))
                }
                "crm_complete_reminder" -> {
                    val c = domain.completeReminder(a.str("target", max = 200) ?: throw IllegalArgumentException("target required"))
                    contact(c)
                }
                "crm_reschedule" -> {
                    val c = domain.rescheduleReminder(
                        a.str("target", max = 200) ?: throw IllegalArgumentException("target required"),
                        a.str("followUp", max = 32) ?: throw IllegalArgumentException("followUp required"),
                    )
                    contact(c)
                }
                "crm_merge" -> {
                    val result = domain.mergeAccounts(
                        a.str("target", max = 200) ?: throw IllegalArgumentException("target required"),
                        a.str("secondaryTarget", max = 200) ?: throw IllegalArgumentException("secondaryTarget required"),
                        a.str("alias", max = 200).orEmpty(),
                    )
                    buildJsonObject {
                        put("ok", true)
                        put("merged", result.merged)
                        put("personId", result.primary.personId)
                        result.mergedDisplayName?.let { put("mergedDisplayName", it) }
                    }
                }
                "takeover", "resume" -> {
                    val target = a.str("target", max = 200) ?: throw IllegalArgumentException("target required")
                    val checkpoint = if (a.str("action") == "takeover") {
                        domain.takeover(target, a.str("reason", max = 200).orEmpty())
                    } else {
                        domain.resume(target)
                    }
                    checkpoint(checkpoint)
                }
                "monitor_preview" -> {
                    val target = a.str("target", max = 200) ?: throw IllegalArgumentException("target required")
                    if (automaticMonitor && domain.resolvePerson(target) == null) {
                        return ToolExecution(failed("monitor_contact_not_enrolled"))
                    }
                    val incoming = a.str("incomingText", max = 4_000) ?: throw IllegalArgumentException("incomingText required")
                    val message = IncomingMessage(
                        target = target,
                        conversationId = a.str("conversationId", max = 200) ?: target,
                        messageId = a.str("messageId", max = 200),
                        text = incoming,
                        occurredAt = Instant.now(),
                        source = "wemika_phone",
                        timeMarker = a.str("timeMarker", max = 80).orEmpty(),
                        precedingSelfText = a.str("precedingSelfText", max = 4_000).orEmpty(),
                    )
                    val result = domain.processIncoming(
                        message = message,
                        autoReply = false,
                        mode = ReplyMode.PREVIEW,
                        replyTextOverride = a.str("replyText", max = 4_000),
                    )
                    process(result)
                }
                "send_current" -> sendCurrent(domain, a, ctx)
                else -> failed("unknown_action")
            }.let(::ToolExecution)
        } catch (e: WemikaValidationException) {
            ToolExecution(failed("validation_error", e.message.orEmpty()))
        } catch (e: IllegalArgumentException) {
            ToolExecution(failed("invalid_arguments", e.message.orEmpty()))
        }
    }

    private fun overview(domain: WemikaDomain) = buildJsonObject {
        put("ok", true)
        val people = domain.allContacts()
        put("contactCount", people.size)
        put("contacts", JsonArray(people.map(::contactJson)))
        val reminders = domain.listReminders()
        put("dueCount", reminders.due.size)
        put("upcomingCount", reminders.upcoming.size)
    }

    private fun reminders(domain: WemikaDomain) = buildJsonObject {
        put("ok", true)
        val reminders = domain.listReminders()
        put("due", JsonArray(reminders.due.map(::reminderJson)))
        put("upcoming", JsonArray(reminders.upcoming.map(::reminderJson)))
    }

    private fun analysis(result: WemikaAnalysis) = buildJsonObject {
        put("ok", true)
        put("personId", result.personId)
        put("displayName", result.displayName)
        put("messageCount", result.messageCount)
        put("baseScore", result.baseScore)
        put("compositeScore", result.compositeScore)
        put("signalLevel", result.signalLevel)
        put("interactionPattern", result.interactionPattern)
        put("needinessPenalty", result.needinessPenalty)
        put("inferredStage", result.inferredStage.wireValue)
        put("dimensions15", JsonArray(result.dimensions15.map { metric -> buildJsonObject {
            put("key", metric.key); put("label", metric.label); put("description", metric.description)
            put("raw", metric.raw); put("normalized", metric.normalized); put("confidence", metric.confidence); put("sampleSize", metric.sampleSize)
        } }))
        put("salesSignals", buildJsonObject {
            put("meetingCount", result.salesSignals.meetingCount)
            put("dealStage", result.salesSignals.dealStage)
            put("budgetKnown", result.salesSignals.budgetKnown)
            put("decisionChain", result.salesSignals.decisionChain)
            put("competition", result.salesSignals.competition)
            put("urgency", result.salesSignals.urgency)
            put("keywordHits", result.salesSignals.keywordHits)
        })
        put("formulas", buildJsonObject {
            put("bq", result.formulas.bq); put("bsp", result.formulas.bsp); put("bws", result.formulas.bws); put("pv", result.formulas.pv)
            put("expectedDealValue", result.formulas.expectedDealValue); put("action", result.formulas.action); put("actionReason", result.formulas.actionReason)
        })
        put("drafts", JsonArray(result.drafts.map { draft -> buildJsonObject {
            put("rank", draft.rank); put("styleTag", draft.styleTag); put("content", draft.content); put("action", draft.action)
        } }))
    }

    private fun contact(contact: WemikaContact) = buildJsonObject {
        put("ok", true)
        put("contact", contactJson(contact))
    }

    private fun checkpoint(checkpoint: MonitorCheckpoint) = buildJsonObject {
        put("ok", true)
        put("checkpoint", checkpointJson(checkpoint))
    }

    private fun process(result: ProcessResult) = buildJsonObject {
        put("ok", true)
        put("status", result.status.name.lowercase())
        put("target", result.target)
        put("signature", result.signature)
        put("incomingText", result.incomingText)
        result.reason.takeIf(String::isNotBlank)?.let { put("reason", it) }
        result.draft?.let { put("replyText", it.replyText); put("needsHumanReview", it.needsHumanReview) }
        put("checkpoint", checkpointJson(result.checkpoint))
    }

    private fun contactJson(contact: WemikaContact) = buildJsonObject {
        put("personId", contact.personId)
        put("displayName", contact.displayName)
        put("stage", contact.stage.wireValue)
        put("manualStageOverride", contact.manualStageOverride)
        put("note", contact.note)
        put("dealValue", contact.dealValue)
        put("tags", JsonArray(contact.tags.sorted().map(::JsonPrimitive)))
        put("aliases", JsonArray(contact.aliases.sorted().map(::JsonPrimitive)))
        contact.followUp?.let { put("followUpBeijing", it.beijing) }
    }

    private fun reminderJson(reminder: Reminder) = buildJsonObject {
        put("displayName", reminder.contact.displayName)
        put("stage", reminder.contact.stage.wireValue)
        put("due", reminder.due)
        put("overdueMinutes", reminder.overdueMinutes)
        reminder.contact.followUp?.let { put("followUpBeijing", it.beijing) }
    }

    private fun checkpointJson(checkpoint: MonitorCheckpoint) = buildJsonObject {
        put("target", checkpoint.target)
        put("takenOver", checkpoint.takenOver)
        put("lastProcessedPeerSig", checkpoint.lastProcessedPeerSig)
        put("pendingGapRetry", checkpoint.pendingGapRetry)
        checkpoint.pendingDraft?.let { put("pendingDraft", it.replyText) }
        checkpoint.interruptedSend?.let { put("interruptedSend", it.reason) }
    }

    private suspend fun sendCurrent(domain: WemikaDomain, a: Args, ctx: ToolContext): JsonObject {
        if (a.bool("confirmSend", false) != true) return failed("confirm_send_required")
        val target = a.str("target", max = 200) ?: return failed("target_required")
        val draft = domain.monitorState(target).pendingDraft ?: return failed("no_pending_draft")
        val sub = ctx.sub ?: return failed("phone_actions_unavailable")
        val title = sub.run(Part.ToolCall("${ctx.callId}.verify-title", "phone_query", buildJsonObject {
            put("text", target); put("limit", 5)
        }.toString()))
        val titleTotal = (title.content["total"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
        if (titleTotal != 1) return failed(if (titleTotal == 0) "target_not_visible" else "target_ambiguous")
        val fields = sub.run(Part.ToolCall("${ctx.callId}.find-editor", "phone_query", buildJsonObject {
            put("role", "EditText"); put("limit", 5)
        }.toString()))
        val matches = (fields.content["matches"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        if (matches.size != 1) return failed(if (matches.isEmpty()) "message_editor_not_found" else "message_editor_ambiguous")
        val editor = matches.single()
        val ref = (editor["editRef"] ?: editor["ref"]) as? JsonPrimitive
        val snapshotId = fields.content["snapshotId"] as? JsonPrimitive
        if (ref == null || snapshotId == null) return failed("editor_reference_missing")
        val typed = sub.run(Part.ToolCall("${ctx.callId}.send", "phone_type_text", buildJsonObject {
            put("ref", ref.content)
            put("snapshotId", snapshotId.content)
            put("text", draft.replyText)
            put("pressEnter", true)
        }.toString()))
        if (typed.content["ok"] != JsonPrimitive(true)) {
            return buildJsonObject {
                put("ok", false)
                put("error", (typed.content["error"] as? JsonPrimitive)?.contentOrNull ?: "send_failed")
            }
        }
        val committed = domain.commitDraftAfterSend(target, draft.replyText)
        return buildJsonObject {
            put("ok", true)
            put("status", "sent")
            put("target", target)
            put("replyText", draft.replyText)
            put("checkpoint", checkpointJson(committed))
        }
    }

    private fun failed(error: String, message: String = "") = buildJsonObject {
        put("ok", false)
        put("error", error)
        if (message.isNotBlank()) put("message", message)
    }

}
