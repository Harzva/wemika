package com.wangzan101.mika.core.cap.wemika

import java.time.Instant

/** Clock is injected so replay and acceptance tests never depend on wall-clock time. */
fun interface WemikaClock {
    fun now(): Instant
}

interface WemikaContactStore {
    fun find(query: String): WemikaContact?
    fun save(contact: WemikaContact): WemikaContact
    fun list(): List<WemikaContact>
    fun remove(query: String): Boolean
    fun merge(primaryQuery: String, secondaryQuery: String, alias: String = ""): MergeResult
}

data class MessageInsertResult(val inserted: Boolean, val message: StoredMessage)

interface WemikaConversationStore {
    fun append(message: IncomingMessage): MessageInsertResult
    fun list(conversationId: String, limit: Int = 100): List<StoredMessage>
    fun listForTarget(target: String, limit: Int = 500): List<StoredMessage> = emptyList()
    fun listForContact(contact: WemikaContact, limit: Int = 500): List<StoredMessage> = listForTarget(contact.displayName, limit)
}

interface WemikaMonitorStateStore {
    fun load(target: String): MonitorCheckpoint?
    fun save(checkpoint: MonitorCheckpoint): MonitorCheckpoint
}

interface WemikaReplyGenerator {
    fun generate(contact: WemikaContact, incoming: IncomingMessage): ReplyDraft
}

interface WemikaOutboundSender {
    fun send(target: String, text: String, mode: ReplyMode): SendReceipt
}

fun interface WemikaHumanGuard {
    fun check(): GuardVerdict
}

interface WemikaRateLimiter {
    fun check(target: String): RateLimitVerdict

    fun record(target: String) = Unit
}

interface WemikaEventSink {
    fun append(type: String, target: String, payload: Map<String, String> = emptyMap())
}

object WemikaNoopAdapters {
    val clock = WemikaClock { Instant.EPOCH }
    val humanGuard = WemikaHumanGuard { GuardVerdict(true) }
    val rateLimiter = object : WemikaRateLimiter {
        override fun check(target: String) = RateLimitVerdict(true)
    }
    val eventSink = object : WemikaEventSink {
        override fun append(type: String, target: String, payload: Map<String, String>) = Unit
    }
}
