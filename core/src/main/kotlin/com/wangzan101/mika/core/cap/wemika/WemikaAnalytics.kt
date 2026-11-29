package com.wangzan101.mika.core.cap.wemika

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

data class WemikaMetricValue(
    val key: String,
    val label: String,
    val description: String,
    val raw: Double,
    val normalized: Double,
    val confidence: Double,
    val sampleSize: Int,
)

data class WemikaSalesSignals(
    val meetingCount: Int,
    val dealStage: Int,
    val budgetKnown: Boolean,
    val decisionChain: Double,
    val competition: Double,
    val urgency: Double,
    val keywordHits: Int,
)

data class WemikaFormulaResult(
    val bq: Double,
    val bsp: Double,
    val bws: Double,
    val pv: Double,
    val expectedDealValue: Double,
    val action: String,
    val actionReason: String,
)

data class WemikaDraft(
    val rank: Int,
    val styleTag: String,
    val content: String,
    val action: String,
)

data class WemikaAnalysis(
    val personId: String,
    val displayName: String,
    val messageCount: Int,
    val baseScore: Double,
    val compositeScore: Double,
    val signalLevel: String,
    val interactionPattern: String,
    val needinessPenalty: Double,
    val dimensions15: List<WemikaMetricValue>,
    val salesSignals: WemikaSalesSignals,
    val formulas: WemikaFormulaResult,
    val inferredStage: CrmStage,
    val drafts: List<WemikaDraft>,
)

/**
 * Pure Kotlin port of the WeChatBot SalesCRM 15D analyzer.
 * The analyzer accepts normalized messages so the Android UI adapter stays out of the business layer.
 */
class WemikaAnalytics(private val clock: WemikaClock = WemikaNoopAdapters.clock) {
    fun analyze(
        contact: WemikaContact,
        messages: List<StoredMessage>,
        momentScore: Double? = null,
        now: Instant = clock.now(),
    ): WemikaAnalysis {
        if (momentScore != null && momentScore !in 0.0..1.0) {
            throw WemikaValidationException("朋友圈互动分须在 0 到 1 之间")
        }
        val ordered = messages.filter { !it.occurredAt.isAfter(now) }.sortedBy { it.occurredAt }
        val peer = ordered.filter { it.direction == MessageDirection.PEER }
        val self = ordered.filter { it.direction == MessageDirection.SELF }
        val sales = salesSignals(ordered)
        val baseDimensions = snapshotDimensions(ordered, sales, momentScore, now)
        val base = baseScore(baseDimensions)
        val neediness = baseDimensions.single { it.key == "neediness_penalty" }.normalized

        // Recompute the same base score as of seven days ago using the available local history.
        // A manually supplied Moments score applies equally to both snapshots so it cannot create a weekly change.
        val priorDate = now.minus(Duration.ofDays(7))
        val priorMessages = ordered.takeWhile { !it.occurredAt.isAfter(priorDate) }
        val priorBase = priorMessages.takeIf { it.isNotEmpty() }?.let {
            baseScore(snapshotDimensions(it, salesSignals(it), momentScore, priorDate))
        }
        val trendRaw = priorBase?.let { base - it } ?: 0.0
        val trend = metric(
            "trend",
            "周综合变化趋势",
            "本期基础分与七天前的本地消息基础分之差",
            trendRaw,
            trendRaw + 0.5,
            if (priorBase == null) 0 else 2,
        )
        val dimensions = baseDimensions + trend
        val composite = clamp(base * neediness + trendRaw * 0.2)
        val signalLevel = when {
            composite >= 0.70 -> "强意向"
            composite >= 0.50 -> "中意向"
            composite >= 0.30 -> "弱意向"
            composite >= 0.15 -> "冷淡"
            else -> "无信号"
        }
        val formulas = formulas(dimensions, sales, composite, contact.dealValue)
        val stage = inferStage(contact, composite, sales)
        val drafts = drafts(contact, stage, formulas, signalLevel)
        return WemikaAnalysis(
            personId = contact.personId,
            displayName = contact.displayName,
            messageCount = ordered.size,
            baseScore = round(base),
            compositeScore = round(composite),
            signalLevel = signalLevel,
            interactionPattern = interactionPattern(peer, self),
            needinessPenalty = neediness,
            dimensions15 = dimensions,
            salesSignals = sales,
            formulas = formulas,
            inferredStage = stage,
            drafts = drafts,
        )
    }

    private fun snapshotDimensions(
        ordered: List<StoredMessage>,
        sales: WemikaSalesSignals,
        momentScore: Double?,
        now: Instant,
    ): List<WemikaMetricValue> {
        val peer = ordered.filter { it.direction == MessageDirection.PEER }
        val self = ordered.filter { it.direction == MessageDirection.SELF }
        val recentCutoff = now.minusSeconds(30L * 86_400L)
        val recent = ordered.filter { !it.occurredAt.isBefore(recentCutoff) }
        val recentPeer = recent.filter { it.direction == MessageDirection.PEER }
        val recentSelf = recent.filter { it.direction == MessageDirection.SELF }
        val fbackRaw = ratio(peer.sumOf { it.text.length }, self.sumOf { it.text.length })
        val fback = normRatio(fbackRaw)
        val latency = latencyMetric(ordered)
        val quality = qualityMetric(peer)
        val personal = personalMetric(peer)
        val emotion = emotionMetric(peer)
        val volatility = volatilityMetric(peer)
        val lastAt = ordered.maxOfOrNull { it.occurredAt }
        val recentValue = lastAt?.let { exp(-Duration.between(it, now).toHours().coerceAtLeast(0) / (24.0 * 30.0)) } ?: 0.0
        val activeDays = recent.map { it.occurredAt.atZone(ZoneId.of("Asia/Shanghai")).toLocalDate() }.distinct().size / 30.0
        val count = clamp(ordered.size / 100.0)
        val volumeTrend = trendRatio(recent.size, ordered.count { it.occurredAt.isBefore(recentCutoff) && !it.occurredAt.isBefore(recentCutoff.minusSeconds(30L * 86_400L)) })
        val latencyTrend = latencyTrend(ordered, recentCutoff)
        val neediness = needinessPenalty(recentPeer.size, recentSelf.size)
        val signal = clamp(sales.keywordHits / 5.0)
        return listOf(
            metric("fback", "回复字数比", "客户相对我方的表达投入度", fbackRaw, fback, ordered.size),
            metric("rlatency", "回复速度比", "双向消息响应速度平衡", latency.raw, latency.normalized, latency.sample),
            metric("fback_quality", "回复质量深度", "正向互动与追问质量", quality, quality, peer.size),
            metric("qscore_personal", "个性化提问频次", "围绕具体场景的深度提问", personal, personal, peer.size),
            metric("escore", "正向情绪表达", "情绪词与正向反馈占比", emotion, emotion, peer.size),
            metric("escore_volatility", "情绪波动度", "情绪起伏与张力变化", volatility, volatility, peer.size),
            metric("recent", "距最后互动新鲜度", "近期活跃衰减", recentValue, recentValue, ordered.size),
            metric("active_days", "30 天活跃天数", "窗口期有效互动天数", activeDays, clamp(activeDays), recent.size),
            metric("msg_count", "有效消息总量", "累计沉淀消息密度", ordered.size.toDouble(), count, ordered.size),
            metric("moments", "朋友圈互动", "操作员提供的归一化点赞、评论互动分", momentScore ?: 0.0, momentScore ?: 0.0, if (momentScore == null) 0 else 1),
            metric("msg_volume_trend", "消息量变化趋势", "近期消息量环比变化", volumeTrend.raw, volumeTrend.normalized, recent.size),
            metric("latency_trend", "响应速度趋势", "近期回复响应提速变化", latencyTrend.raw, latencyTrend.normalized, ordered.size),
            metric("neediness_penalty", "防过度追问惩罚", "我方消息占比过高时的降权系数", neediness, neediness, recent.size),
            metric("signal_flags_score", "购买/询价信号分", "报价、预算、决策人、试用关键信号", sales.keywordHits.toDouble(), signal, ordered.size),
        )
    }

    private data class NumericMetric(val raw: Double, val normalized: Double, val sample: Int)
    private fun metric(key: String, label: String, description: String, raw: Double, normalized: Double, sample: Int) =
        WemikaMetricValue(key, label, description, round(raw), round(clamp(normalized)), confidence(sample), sample)

    private fun formulas(dimensions: List<WemikaMetricValue>, sales: WemikaSalesSignals, composite: Double, dealValue: Double): WemikaFormulaResult {
        val d = dimensions.associateBy { it.key }
        val sp = clamp(0.35 + d.getValue("qscore_personal").normalized * 0.4 + if (sales.budgetKnown) 0.25 else 0.0)
        val fback = d.getValue("fback").normalized.coerceAtLeast(0.15)
        val userInvestment = d.getValue("neediness_penalty").normalized
        val pface = (1.0 - d.getValue("fback_quality").normalized * 0.7 - d.getValue("signal_flags_score").normalized * 0.3).coerceAtLeast(0.05)
        val bq = sp * 0.3 + fback * 0.2 + userInvestment * 0.3 + (1 - pface) * 0.2
        val userDepth = 0.45 + d.getValue("fback_quality").normalized * 0.4
        val targetDepth = 0.40 + d.getValue("qscore_personal").normalized * 0.45
        val targetLatency = 0.8 + (1 - d.getValue("rlatency").normalized) * 0.6
        val userLatency = 0.75 + d.getValue("rlatency").normalized * 0.3
        val bsp = (userDepth / targetDepth.coerceAtLeast(0.01)) * (targetLatency / userLatency.coerceAtLeast(0.01))
        val gapEffect = 0.35 + d.getValue("escore_volatility").normalized * 0.5
        val cpIndex = 0.45 + d.getValue("recent").normalized * 0.4
        val eev = 0.25 + d.getValue("signal_flags_score").normalized * 0.65
        val scarcityLoss = ((1 - d.getValue("neediness_penalty").normalized) * 0.5).coerceAtLeast(0.0)
        val bws = gapEffect * cpIndex + eev - scarcityLoss
        val pSucc = (0.25 + composite * 0.6 + d.getValue("signal_flags_score").normalized * 0.15).coerceIn(0.15, 0.95)
        val pFail = (1 - pSucc).coerceAtLeast(0.05)
        val lossRisk = 0.2 + sales.competition * 0.4
        val pv = pSucc * (0.8 + sales.urgency * 0.4) - pFail * lossRisk
        val action = when {
            bsp < 0.6 || bq < 0.5 -> "reset"
            bws > 0.8 && pv > 0.3 -> "bargain"
            bsp <= 1.5 && pv > 0.0 -> "push"
            else -> "nurture"
        }
        return WemikaFormulaResult(round(bq), round(bsp), round(bws), round(pv), round(dealValue * pSucc), action, "基于 15 维互动、信号和成交风险计算")
    }

    private fun inferStage(contact: WemikaContact, composite: Double, sales: WemikaSalesSignals): CrmStage {
        if (contact.manualStageOverride) return contact.stage
        return when {
            composite >= 0.75 && sales.meetingCount > 0 -> CrmStage.SOLUTION_PROGRESS
            composite >= 0.55 && sales.meetingCount > 0 -> CrmStage.DEEP_CONVERSATION
            composite >= 0.55 -> CrmStage.IN_CONVERSATION
            composite >= 0.35 -> CrmStage.INITIAL_CONTACT
            else -> CrmStage.NEW_LEAD
        }
    }

    private fun drafts(contact: WemikaContact, stage: CrmStage, formulas: WemikaFormulaResult, signal: String): List<WemikaDraft> {
        val first = when (formulas.action) {
            "bargain" -> "结合前面的沟通进度，我把完整方案和报价整理好了，方便的话今天帮您对齐最终交付节点？"
            "push" -> "最近看您对这块关注度比较高，我准备了一份精简落地对照表，方便约 15 分钟快速过一下吗？"
            "reset" -> "最近忙吧，前面整理的资料先发您放着参考，您方便时我们再继续聊。"
            else -> "跟您同步下最新进展，您看目前卡在哪一步最需要我先配合？"
        }
        return listOf(
            WemikaDraft(1, "主推 · 精准推进", first, formulas.action),
            WemikaDraft(2, "备选 · 价值案例培育", "我分享一个同场景客户的近期复盘，您需要的话我发您看下详情。", "nurture"),
            WemikaDraft(3, "备选 · 轻量低压力触达", "不打扰您忙，资料要点先留在这儿，您方便时看一眼就行。", "maintain"),
        )
    }

    private fun salesSignals(messages: List<StoredMessage>): WemikaSalesSignals {
        val text = messages.joinToString(" ") { it.text }
        val meeting = listOf("见面", "电话", "通话", "会议", "面谈", "视频", "语音", "聊一下", "拜访").count { text.contains(it) }
        val budget = listOf("预算", "价格", "多少钱", "费用", "报价", "价位", "成本").any { text.contains(it) }
        val decision = listOf("老板", "领导", "负责人", "决定", "审批", "流程", "采购", "合同").any { text.contains(it) }
        val competition = listOf("竞品", "其他", "对比", "选型", "别家", "另外一家").any { text.contains(it) }
        val urgencyHits = listOf("尽快", "紧急", "马上", "立刻", "这周", "本周", "下周", "月底", "季度").count { text.contains(it) }
        val hits = listOf(budget, decision, competition, urgencyHits > 0, text.contains("试用") || text.contains("需求")).count { it }
        val stage = when {
            decision -> 3
            budget -> 2
            meeting > 0 -> 1
            else -> 0
        }
        return WemikaSalesSignals(meeting, stage, budget, if (decision) 0.5 else 0.0, if (competition) 0.5 else 0.0, (urgencyHits / 5.0).coerceAtMost(1.0), hits)
    }

    private fun latencyMetric(messages: List<StoredMessage>): NumericMetric {
        val self = mutableListOf<Long>()
        val peer = mutableListOf<Long>()
        messages.groupBy { it.conversationId }.values.flatMap { it.zipWithNext() }.forEach { (a, b) ->
            val gap = Duration.between(a.occurredAt, b.occurredAt).seconds
            if (gap in 1..14_400 && a.direction != b.direction) {
                if (b.direction == MessageDirection.SELF) self += gap else peer += gap
            }
        }
        if (self.isEmpty() || peer.isEmpty()) return NumericMetric(0.0, 0.0, self.size + peer.size)
        val raw = self.average() / peer.average().coerceAtLeast(1.0)
        return NumericMetric(raw, normRatio(raw), self.size + peer.size)
    }

    private fun latencyTrend(messages: List<StoredMessage>, cutoff: Instant): NumericMetric {
        val current = latencyMetric(messages.filter { !it.occurredAt.isBefore(cutoff) }).normalized
        val previous = latencyMetric(messages.filter { it.occurredAt.isBefore(cutoff) }).normalized
        return NumericMetric(current - previous, clamp(current - previous + 0.5), messages.size)
    }

    private fun qualityMetric(messages: List<StoredMessage>): Double {
        if (messages.isEmpty()) return 0.0
        val good = messages.count { it.text.length >= 12 || it.text.contains("?") || it.text.contains("？") || POSITIVE.any(it.text::contains) }
        return good.toDouble() / messages.size
    }

    private fun personalMetric(messages: List<StoredMessage>): Double {
        if (messages.isEmpty()) return 0.0
        val good = messages.count { it.text.contains("我") || it.text.contains("我们") || it.text.contains("需求") || it.text.contains("场景") || it.text.contains("预算") }
        return good.toDouble() / messages.size
    }

    private fun emotionMetric(messages: List<StoredMessage>): Double {
        if (messages.isEmpty()) return 0.0
        return messages.count { POSITIVE.any(it.text::contains) }.toDouble() / messages.size
    }

    private fun volatilityMetric(messages: List<StoredMessage>): Double {
        if (messages.size < 2) return 0.0
        val values = messages.map { if (POSITIVE.any(it.text::contains)) 1.0 else if (NEGATIVE.any(it.text::contains)) -1.0 else 0.0 }
        val avg = values.average(); return clamp(sqrt(values.sumOf { (it - avg).pow(2) } / values.size))
    }

    private fun needinessPenalty(peer: Int, self: Int): Double {
        val total = peer + self
        if (total == 0) return 1.0
        return (1.0 - (self.toDouble() / total * 0.6)).coerceIn(0.35, 1.0)
    }

    private fun interactionPattern(peer: List<StoredMessage>, self: List<StoredMessage>): String = when {
        peer.isEmpty() -> "silent"
        self.size > peer.size * 2 -> "free_consulting"
        peer.size > self.size * 2 -> "buyer"
        else -> "neutral"
    }

    private fun baseScore(dimensions: List<WemikaMetricValue>): Double {
        val weighted = dimensions.filter { it.key !in setOf("neediness_penalty", "signal_flags_score") }
        return weighted.map { it.normalized }.average().coerceIn(0.0, 1.0)
    }

    private fun ratio(a: Int, b: Int): Double = if (b == 0) 0.0 else a.toDouble() / b
    private fun normRatio(value: Double): Double = if (value < 0) 0.0 else value / (1.0 + value)
    private fun trendRatio(current: Int, previous: Int): NumericMetric {
        if (previous == 0) return NumericMetric(0.0, 0.5, current)
        val raw = current.toDouble() / previous - 1.0
        return NumericMetric(raw, clamp(raw + 0.5), current + previous)
    }
    private fun confidence(sample: Int): Double = when {
        sample >= 100 -> 0.9
        sample >= 20 -> 0.7
        sample > 0 -> 0.3 + sample / 20.0 * 0.4
        else -> 0.0
    }.coerceIn(0.0, 1.0)
    private fun clamp(value: Double, low: Double = 0.0, high: Double = 1.0) = value.coerceIn(low, high)
    private fun round(value: Double) = "%.4f".format(java.util.Locale.US, value).toDouble()

    companion object {
        private val POSITIVE = listOf("好", "满意", "认可", "可以", "谢谢", "喜欢", "期待", "方便")
        private val NEGATIVE = listOf("不行", "不考虑", "太贵", "拒绝", "没空", "不需要")
    }
}
