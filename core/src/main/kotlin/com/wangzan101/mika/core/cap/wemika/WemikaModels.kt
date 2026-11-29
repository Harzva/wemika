package com.wangzan101.mika.core.cap.wemika

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

const val WEMIKA_MONITOR_CONVERSATION = "wemika-monitor"

object WemikaInstantSerializer : KSerializer<Instant> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("WemikaInstant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant = try {
        Instant.parse(decoder.decodeString())
    } catch (e: Exception) {
        throw SerializationException("Invalid WeMika timestamp", e)
    }
}

/** The business stages used by the migrated SalesCRM funnel. */
@Serializable
enum class CrmStage(val wireValue: String) {
    NEW_LEAD("新线索"),
    INITIAL_CONTACT("初步接触"),
    IN_CONVERSATION("沟通中"),
    DEEP_CONVERSATION("深入沟通"),
    QUOTED("已报价"),
    SOLUTION_PROGRESS("方案推进"),
    WON("已成交"),
    PAUSED("暂缓"),
    LOST("退出/失败"),
    ;

    companion object {
        private val aliases = mapOf(
            "未识别" to NEW_LEAD,
            "线索" to NEW_LEAD,
            "已会面" to IN_CONVERSATION,
            "持续跟进" to DEEP_CONVERSATION,
            "签约确认" to WON,
        )

        fun parse(value: String): CrmStage {
            val clean = value.trim()
            return entries.firstOrNull { it.wireValue == clean || it.name == clean } ?: aliases[clean]
            ?: throw WemikaValidationException("无效 CRM 阶段: $value")
        }
    }
}

@Serializable
enum class CareLevel { SPECIAL_CARE, VIP, NORMAL }

@Serializable
enum class MessageDirection { PEER, SELF, SYSTEM }

@Serializable
enum class ReplyMode {
    /** Generate and persist a draft without invoking an outbound adapter. */
    PREVIEW,
    /** Let an adapter verify the prepared message without sending it. */
    SILENT_VERIFY,
    /** Invoke the outbound adapter and require its sent receipt. */
    LIVE,
}

@Serializable
enum class ProcessStatus {
    DUPLICATE,
    SKIPPED_SELF,
    PREVIEW_READY,
    TAKEN_OVER_DRAFT,
    HANDOFF_PREVIEW,
    HANDOFF_SENT,
    SENT,
    PAUSED_HUMAN,
    RATE_LIMITED,
    SEND_FAILED,
}

@Serializable
data class CrmAccount(
    val accountId: String,
    val channel: String,
    val externalId: String,
    val conversationId: String,
    val displayName: String = "",
    val remark: String = "",
    val nickname: String = "",
)

@Serializable
data class ContactPolicy(
    val target: String,
    val normalizedTarget: String = normalizeTarget(target),
    val alias: String = "",
    val role: String = "friend",
    val personaId: String = "warm-companion",
    val scheduledEnabled: Boolean = true,
    val cronHint: String = "0 9,21 * * *",
    val autoReplyEnabled: Boolean = true,
    val notes: String = "",
    val specialCare: Boolean = false,
    val careLevel: CareLevel = CareLevel.NORMAL,
    val careTags: Set<String> = emptySet(),
    val followUpDays: Int = 7,
)

@Serializable
data class WemikaContact(
    val personId: String,
    val displayName: String,
    val realName: String = "",
    val stage: CrmStage = CrmStage.NEW_LEAD,
    val manualStageOverride: Boolean = false,
    val note: String = "",
    val followUp: FollowUpAt? = null,
    val dealValue: Double = 0.0,
    val tags: Set<String> = emptySet(),
    val aliases: Set<String> = emptySet(),
    val accounts: List<CrmAccount> = emptyList(),
    val policy: ContactPolicy = ContactPolicy(displayName),
    @Serializable(with = WemikaInstantSerializer::class) val createdAt: Instant,
    @Serializable(with = WemikaInstantSerializer::class) val updatedAt: Instant,
)

@Serializable
data class FollowUpAt(@Serializable(with = WemikaInstantSerializer::class) val utc: Instant, val beijing: String)

@Serializable
data class Reminder(val contact: WemikaContact, val due: Boolean, val overdueMinutes: Long)

@Serializable
data class ReminderSummary(
    @Serializable(with = WemikaInstantSerializer::class) val checkedAt: Instant,
    val due: List<Reminder>,
    val upcoming: List<Reminder>,
)

@Serializable
data class IncomingMessage(
    val target: String,
    val conversationId: String,
    val messageId: String? = null,
    val direction: MessageDirection = MessageDirection.PEER,
    val text: String,
    @Serializable(with = WemikaInstantSerializer::class) val occurredAt: Instant,
    val source: String = "unknown",
    val timeMarker: String = "",
    val precedingSelfText: String = "",
) {
    val signature: String
        get() = WemikaIds.messageSignature(target, timeMarker, text, precedingSelfText)

    val idempotencyKey: String
        get() = messageId?.trim()?.takeIf { it.isNotEmpty() }?.let { "$source:$it" } ?: signature
}

@Serializable
data class StoredMessage(
    val messageId: String,
    val conversationId: String,
    val target: String,
    val direction: MessageDirection,
    val text: String,
    @Serializable(with = WemikaInstantSerializer::class) val occurredAt: Instant,
    val source: String,
    val signature: String,
    val idempotencyKey: String,
)

@Serializable
data class ReplyDraft(
    val signature: String,
    val incomingText: String,
    val replyText: String,
    val personaId: String,
    val basis: String = "",
    @Serializable(with = WemikaInstantSerializer::class) val createdAt: Instant,
    val needsHumanReview: Boolean = false,
)

@Serializable
data class InterruptedSend(
    val signature: String,
    val target: String,
    val incomingText: String,
    val replyText: String,
    val attempts: Int = 1,
    val reason: String,
    @Serializable(with = WemikaInstantSerializer::class) val updatedAt: Instant,
)

@Serializable
data class MonitorCheckpoint(
    val target: String,
    val normalizedTarget: String = normalizeTarget(target),
    val lastProcessedPeerSig: String = "",
    val lastProcessedPeerText: String = "",
    val lastSeenPreview: String = "",
    val lastOutboundText: String = "",
    val recentOutboundTexts: List<String> = emptyList(),
    val takenOver: Boolean = false,
    val takeoverReason: String = "",
    @Serializable(with = WemikaInstantSerializer::class) val takeoverAt: Instant? = null,
    val pendingDraft: ReplyDraft? = null,
    val interruptedSend: InterruptedSend? = null,
    @Serializable(with = WemikaInstantSerializer::class) val lastRepliedAt: Instant? = null,
    val lastRateLimitReason: String = "",
    val pendingGapRetry: Boolean = false,
    val version: Long = 0,
    @Serializable(with = WemikaInstantSerializer::class) val updatedAt: Instant? = null,
)

data class GuardVerdict(val canOperate: Boolean, val reason: String = "")

data class RateLimitVerdict(val allowed: Boolean, val reason: String = "")

@Serializable
data class SendReceipt(
    val status: String,
    val sent: Boolean,
    val mode: ReplyMode,
    val error: String = "",
)

@Serializable
data class ProcessResult(
    val status: ProcessStatus,
    val target: String,
    val signature: String,
    val incomingText: String,
    val draft: ReplyDraft? = null,
    val send: SendReceipt? = null,
    val checkpoint: MonitorCheckpoint,
    val reason: String = "",
)

@Serializable
data class MergeResult(
    val primary: WemikaContact,
    val merged: Boolean,
    val mergedDisplayName: String? = null,
)

class WemikaValidationException(message: String) : IllegalArgumentException(message)

object WemikaIds {
    fun personId(displayName: String): String = "person_${sha1(normalizeTarget(displayName)).take(10)}"

    fun accountId(channel: String, externalId: String): String =
        "account_${sha1("${normalizeTarget(channel)}:${normalizeTarget(externalId)}").take(12)}"

    fun messageSignature(target: String, timeMarker: String, text: String, precedingSelfText: String): String =
        sha1(listOf(target, timeMarker, text.trim(), precedingSelfText.trim()).joinToString("\u0000")).take(20)

    private fun sha1(value: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(value.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

object BeijingTime {
    private val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")
    private val zone = ZoneId.of("Asia/Shanghai")

    fun parse(value: String?): FollowUpAt? {
        if (value == null || value.isBlank()) return null
        val clean = value.trim().replaceFirst(Regex("^(\\d{4}-\\d{2}-\\d{2})\\s+"), "$1T")
        if (!Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}").matches(clean)) {
            throw WemikaValidationException("跟进时间必须为 YYYY-MM-DDTHH:MM（北京时间）")
        }
        val local = try {
            LocalDateTime.parse(clean, formatter)
        } catch (e: DateTimeParseException) {
            throw WemikaValidationException("请输入有效的北京时间日期与时间")
        }
        if (local.year < 2000) throw WemikaValidationException("跟进时间年份须在 2000 年或之后")
        return FollowUpAt(local.atZone(zone).toInstant(), local.format(formatter))
    }

    fun format(instant: Instant): String = formatter.format(instant.atZone(zone))
}

fun normalizeTarget(value: String): String = value.trim().replace(Regex("\\s+"), " ").lowercase()
