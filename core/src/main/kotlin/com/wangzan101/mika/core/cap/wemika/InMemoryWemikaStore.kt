package com.wangzan101.mika.core.cap.wemika

import java.time.Instant

/**
 * Deterministic in-memory adapters for the domain kernel and contract tests.
 * Production adapters can persist the same records in SQLite or another store.
 */
class InMemoryWemikaStore : WemikaContactStore, WemikaConversationStore, WemikaMonitorStateStore {
    private val contacts = linkedMapOf<String, WemikaContact>()
    private val aliases = linkedMapOf<String, String>()
    private val messagesByConversation = linkedMapOf<String, MutableList<StoredMessage>>()
    private val messageKeys = linkedSetOf<String>()
    private val monitorStates = linkedMapOf<String, MonitorCheckpoint>()

    @Synchronized
    override fun find(query: String): WemikaContact? {
        val key = normalizeTarget(query)
        if (key.isEmpty()) return null
        val personId = aliases[key] ?: contacts[key]?.personId
        return personId?.let { contacts.values.firstOrNull { contact -> contact.personId == it } }
    }

    @Synchronized
    override fun save(contact: WemikaContact): WemikaContact {
        require(contact.displayName.isNotBlank()) { "联系人名称不能为空" }
        val previous = contacts.values.firstOrNull { it.personId == contact.personId }
        if (previous != null) {
            contacts.remove(normalizeTarget(previous.displayName))
            previous.aliases.forEach { aliases.remove(normalizeTarget(it)) }
            previous.policy.alias.takeIf { it.isNotBlank() }?.let { aliases.remove(normalizeTarget(it)) }
        }
        contacts[normalizeTarget(contact.displayName)] = contact
        aliases[normalizeTarget(contact.displayName)] = contact.personId
        contact.aliases.filter(String::isNotBlank).forEach { aliases[normalizeTarget(it)] = contact.personId }
        contact.policy.alias.takeIf { it.isNotBlank() }?.let { aliases[normalizeTarget(it)] = contact.personId }
        return contact
    }

    @Synchronized
    override fun list(): List<WemikaContact> = contacts.values.toList()

    @Synchronized
    override fun remove(query: String): Boolean {
        val contact = find(query) ?: return false
        contacts.remove(normalizeTarget(contact.displayName))
        aliases.entries.removeIf { it.value == contact.personId }
        return true
    }

    @Synchronized
    override fun merge(primaryQuery: String, secondaryQuery: String, alias: String): MergeResult {
        val primary = find(primaryQuery) ?: throw WemikaValidationException("未找到主联系人: $primaryQuery")
        val secondary = find(secondaryQuery)
            ?: throw WemikaValidationException("未找到待合并联系人: $secondaryQuery")
        if (primary.personId == secondary.personId) {
            if (alias.isNotBlank()) save(primary.copy(aliases = primary.aliases + alias.trim()))
            return MergeResult(find(primary.personId) ?: primary, merged = false)
        }

        val merged = primary.copy(
            realName = primary.realName.ifBlank { secondary.realName },
            note = primary.note.ifBlank { secondary.note },
            dealValue = if (primary.dealValue != 0.0) primary.dealValue else secondary.dealValue,
            tags = primary.tags + secondary.tags,
            aliases = primary.aliases + secondary.aliases + secondary.displayName +
                listOf(secondary.policy.alias, alias.trim()).filter(String::isNotBlank),
            accounts = primary.accounts + secondary.accounts,
            policy = primary.policy.copy(
                alias = primary.policy.alias.ifBlank { secondary.policy.alias },
                careTags = primary.policy.careTags + secondary.policy.careTags,
            ),
            updatedAt = maxOf(primary.updatedAt, secondary.updatedAt),
        )
        remove(secondary.displayName)
        save(merged)
        return MergeResult(merged, merged = true, mergedDisplayName = secondary.displayName)
    }

    @Synchronized
    override fun append(message: IncomingMessage): MessageInsertResult {
        val stored = StoredMessage(
            messageId = message.messageId?.takeIf { it.isNotBlank() } ?: message.signature,
            conversationId = message.conversationId,
            target = message.target,
            direction = message.direction,
            text = message.text,
            occurredAt = message.occurredAt,
            source = message.source,
            signature = message.signature,
            idempotencyKey = message.idempotencyKey,
        )
        val duplicate = message.idempotencyKey in messageKeys || messagesByConversation.values.any {
            it.any { existing -> existing.signature == message.signature }
        }
        if (duplicate) return MessageInsertResult(inserted = false, message = stored)
        messageKeys += message.idempotencyKey
        messagesByConversation.getOrPut(message.conversationId) { mutableListOf() }.add(stored)
        return MessageInsertResult(inserted = true, message = stored)
    }

    @Synchronized
    override fun list(conversationId: String, limit: Int): List<StoredMessage> =
        messagesByConversation[conversationId].orEmpty().takeLast(limit.coerceAtLeast(1))

    @Synchronized
    override fun listForTarget(target: String, limit: Int): List<StoredMessage> =
        messagesFor(setOf(normalizeTarget(target)), emptySet(), limit)

    @Synchronized
    override fun listForContact(contact: WemikaContact, limit: Int): List<StoredMessage> {
        val targets = (contact.aliases + contact.displayName + contact.policy.alias)
            .map(::normalizeTarget).filter { it.isNotEmpty() && aliases[it] == contact.personId }.toSet()
        val conversations = contact.accounts.map { it.conversationId }.filter(String::isNotBlank).toSet()
        return messagesFor(targets, conversations, limit)
    }

    private fun messagesFor(targets: Set<String>, conversations: Set<String>, limit: Int): List<StoredMessage> =
        messagesByConversation.values.asSequence().flatten()
            .filter { it.conversationId in conversations || normalizeTarget(it.target) in targets }
            .sortedBy { it.occurredAt }
            .toList()
            .takeLast(limit.coerceAtLeast(1))

    @Synchronized
    override fun load(target: String): MonitorCheckpoint? = monitorStates[normalizeTarget(target)]

    @Synchronized
    override fun save(checkpoint: MonitorCheckpoint): MonitorCheckpoint {
        val next = checkpoint.copy(
            version = checkpoint.version + 1,
            updatedAt = checkpoint.updatedAt ?: Instant.EPOCH,
        )
        monitorStates[next.normalizedTarget] = next
        return next
    }

    @Synchronized
    fun contactsSnapshot(): List<WemikaContact> = contacts.values.toList()

    @Synchronized
    fun messagesSnapshot(): List<StoredMessage> = messagesByConversation.values.flatten()

    @Synchronized
    fun checkpointsSnapshot(): List<MonitorCheckpoint> = monitorStates.values.toList()

    @Synchronized
    fun restore(
        restoredContacts: List<WemikaContact>,
        restoredMessages: List<StoredMessage>,
        restoredCheckpoints: List<MonitorCheckpoint>,
    ) {
        contacts.clear()
        aliases.clear()
        messagesByConversation.clear()
        messageKeys.clear()
        monitorStates.clear()
        restoredContacts.forEach(::save)
        restoredMessages.forEach { message ->
            messagesByConversation.getOrPut(message.conversationId) { mutableListOf() }.add(message)
            messageKeys += message.idempotencyKey
        }
        restoredCheckpoints.forEach { monitorStates[it.normalizedTarget] = it }
    }
}
