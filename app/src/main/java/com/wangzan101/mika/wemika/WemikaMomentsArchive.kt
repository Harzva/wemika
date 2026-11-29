package com.wangzan101.mika.wemika

import com.wangzan101.mika.core.cap.wemika.normalizeTarget
import com.wangzan101.mika.core.workspace.AtomicFiles
import java.io.File
import java.time.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal data class WemikaMomentsReview(
    val posts: List<WemikaMomentPost>,
    val count7d: Int,
    val count30d: Int,
    val undated: Int,
)

/** An archive of visible observations grouped by the selected contact label on this device. */
internal class WemikaMomentsArchive(filesDir: File) {
    private val file = File(filesDir, "wemika/moments.json")
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun save(contact: String, posts: List<WemikaMomentPost>): WemikaMomentsReview {
        val key = normalizeTarget(contact)
        require(key.isNotEmpty()) { "A Moments archive requires a contact label" }
        val today = LocalDate.now()
        val archive = read()
        val merged = archive.contacts[key].orEmpty().associateBy(ArchivedPost::key).toMutableMap()
        for (post in posts) {
            val date = confirmedDate(post.date, today)?.toString()
            val observation = ArchivedPost(date, post.title.trim(), post.kind.trim(), post.liked)
            val postKey = observation.key()
            merged[postKey] = observation.copy(liked = observation.liked ?: merged[postKey]?.liked)
        }
        val saved = merged.values.toList()
        if (archive.contacts[key] != saved) {
            val updated = archive.copy(contacts = archive.contacts + (key to saved))
            file.parentFile?.mkdirs()
            val written = AtomicFiles.write(file, json.encodeToString(Archive.serializer(), updated),
                durable = true, move = AtomicFiles.Move.AtomicThenRename)
            check(written) { "Could not replace the Moments archive" }
        }
        return summarize(saved, today)
    }

    @Synchronized
    fun review(contact: String): WemikaMomentsReview? = read().contacts[normalizeTarget(contact)]?.let {
        summarize(it, LocalDate.now())
    }

    private fun read(): Archive = if (file.exists()) json.decodeFromString(Archive.serializer(), file.readText()) else Archive()

    private fun summarize(posts: List<ArchivedPost>, today: LocalDate): WemikaMomentsReview {
        val dates = posts.mapNotNull { confirmedDate(it.date, today) }
        val weekStart = today.minusDays(6)
        val monthStart = today.minusDays(29)
        return WemikaMomentsReview(
            posts = posts.sortedByDescending { it.date }.map { WemikaMomentPost(it.date, it.title, it.kind, it.liked) },
            count7d = dates.count { !it.isBefore(weekStart) },
            count30d = dates.count { !it.isBefore(monthStart) },
            undated = posts.size - dates.size,
        )
    }

    private fun confirmedDate(value: String?, today: LocalDate): LocalDate? = value?.let {
        runCatching { LocalDate.parse(it) }.getOrNull()?.takeUnless { date -> date.isAfter(today) }
    }

    @Serializable
    private data class Archive(val contacts: Map<String, List<ArchivedPost>> = emptyMap())

    @Serializable
    private data class ArchivedPost(val date: String?, val title: String, val kind: String, val liked: Boolean?) {
        fun key() = Triple(date, title.replace(whitespace, " "), kind)
    }

    private companion object {
        val whitespace = Regex("\\s+")
    }
}
