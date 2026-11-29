package com.wangzan101.mika.core.cap.wemika

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Atomic JSON persistence used by the Android host until the SQLite adapter lands. */
class JsonWemikaStore(private val file: File) : WemikaContactStore, WemikaConversationStore, WemikaMonitorStateStore {
    @Serializable
    private data class Snapshot(
        val contacts: List<WemikaContact> = emptyList(),
        val messages: List<StoredMessage> = emptyList(),
        val checkpoints: List<MonitorCheckpoint> = emptyList(),
    )

    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
    }
    private val memory = InMemoryWemikaStore()

    init {
        reload()
    }

    @Synchronized
    override fun find(query: String): WemikaContact? = memory.find(query)

    @Synchronized
    override fun save(contact: WemikaContact): WemikaContact = memory.save(contact).also { persist() }

    @Synchronized
    override fun list(): List<WemikaContact> = memory.list()

    @Synchronized
    override fun remove(query: String): Boolean = memory.remove(query).also { if (it) persist() }

    @Synchronized
    override fun merge(primaryQuery: String, secondaryQuery: String, alias: String): MergeResult =
        memory.merge(primaryQuery, secondaryQuery, alias).also { persist() }

    @Synchronized
    override fun append(message: IncomingMessage): MessageInsertResult =
        memory.append(message).also { if (it.inserted) persist() }

    @Synchronized
    override fun list(conversationId: String, limit: Int): List<StoredMessage> = memory.list(conversationId, limit)

    @Synchronized
    override fun listForTarget(target: String, limit: Int): List<StoredMessage> = memory.listForTarget(target, limit)

    @Synchronized
    override fun listForContact(contact: WemikaContact, limit: Int): List<StoredMessage> = memory.listForContact(contact, limit)

    @Synchronized
    override fun load(target: String): MonitorCheckpoint? = memory.load(target)

    @Synchronized
    override fun save(checkpoint: MonitorCheckpoint): MonitorCheckpoint = memory.save(checkpoint).also { persist() }

    @Synchronized
    fun reload() {
        if (!file.isFile) return
        runCatching { json.decodeFromString<Snapshot>(file.readText()) }.onSuccess { snapshot ->
            memory.restore(snapshot.contacts, snapshot.messages, snapshot.checkpoints)
        }
    }

    @Synchronized
    private fun persist() {
        file.parentFile?.mkdirs()
        val snapshot = Snapshot(memory.contactsSnapshot(), memory.messagesSnapshot(), memory.checkpointsSnapshot())
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(json.encodeToString(Snapshot.serializer(), snapshot))
        try {
            Files.move(
                temp.toPath(), file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
        }
    }
}
