package com.wangzan101.mika.wemika

import com.wangzan101.mika.core.cap.wemika.normalizeTarget
import com.wangzan101.mika.core.workspace.AtomicFiles
import java.io.File
import java.text.Normalizer
import java.time.Clock
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal data class WemikaMomentsReview(
    val posts: List<WemikaMomentPost>,
    val count7d: Int,
    val count30d: Int,
    val undated: Int,
    val partial: Int,
    val confirmedCount: Int,
    val countsByMonth: Map<String, Int>,
)

/** An archive of visible observations grouped by the selected contact label on this device. */
internal class WemikaMomentsArchive(filesDir: File, private val clock: Clock = Clock.systemDefaultZone()) {
    private val file = File(filesDir, "wemika/moments.json")
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun save(contact: String, posts: List<WemikaMomentPost>): WemikaMomentsReview {
        val key = normalizeTarget(contact)
        require(key.isNotEmpty()) { "A Moments archive requires a contact label" }
        val today = LocalDate.now(clock)
        val archive = read()
        val merged = archive.contacts[key].orEmpty().associateBy(ArchivedPost::identity).toMutableMap()
        val current = posts.map { post ->
            val date = confirmedDate(post.date, today)?.toString()
            ArchivedPost(date, post.title.trim(), post.kind.trim(), post.liked,
                if (date == null) null else minute(post.publishedTime), post.complete)
        }.groupBy(ArchivedPost::identity)
        for ((identity, observations) in current) {
            val latest = observations.last()
            val existing = merged[identity]
            // The capture has proved that these rows occupy distinct positions within this pass.
            // Across passes, only the maximum observed count is safe without exact posting times.
            val count = if (latest.publishedTime == null) maxOf(existing?.occurrences ?: 0, observations.size) else 1
            merged[identity] = latest.copy(
                liked = observations.asReversed().firstNotNullOfOrNull { it.liked } ?: existing?.liked,
                occurrences = count,
            )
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
        summarize(it, LocalDate.now(clock))
    }

    private fun read(): Archive = if (file.exists()) json.decodeFromString(Archive.serializer(), file.readText()) else Archive()

    private fun summarize(posts: List<ArchivedPost>, today: LocalDate): WemikaMomentsReview {
        val full = posts.filter { it.hasFullTitle }.groupBy { it.caption() }
            .mapValues { (_, observations) -> observations.toMutableList() }
        val completeRows = full.values.flatMap(::reconcileTimes).groupBy { it.date to it.kind }
        val standalone = mutableListOf<ArchivedPost>()
        val ambiguous = mutableListOf<ArchivedPost>()
        for (post in posts.filterNot { it.hasFullTitle }) {
            val matching = completeRows[post.date to post.kind].orEmpty().filter { it.matchesTruncated(post) }
            when (matching.size) {
                0 -> standalone += post
                1 -> full.getValue(matching.single().caption()).add(post)
                else -> ambiguous += post
            }
        }
        val confirmed = full.values.flatMap(::reconcileTimes) + standalone.groupBy { it.caption() }.values.flatMap(::reconcileTimes)
        // An ambiguous truncated post stays visible as evidence without implying another distinct post.
        val visible = confirmed + ambiguous.groupBy { it.caption() }.values.flatMap(::reconcileTimes)
        val dates = confirmed.mapNotNull { confirmedDate(it.date, today) }
        val weekStart = today.minusDays(6)
        val monthStart = today.minusDays(29)
        return WemikaMomentsReview(
            posts = visible.sortedWith(compareByDescending<ArchivedPost> { it.date }.thenByDescending { it.publishedTime })
                .map { WemikaMomentPost(it.date, it.title, it.kind, it.liked, it.publishedTime, it.hasFullTitle) },
            count7d = dates.count { !it.isBefore(weekStart) },
            count30d = dates.count { !it.isBefore(monthStart) },
            undated = visible.count { confirmedDate(it.date, today) == null },
            partial = visible.count { !it.hasFullTitle },
            confirmedCount = confirmed.size,
            countsByMonth = dates.groupingBy { YearMonth.from(it).toString() }.eachCount(),
        )
    }

    /** Day-only observations can overlap timed posts. Retain the proven minimum count. */
    private fun reconcileTimes(posts: List<ArchivedPost>): List<ArchivedPost> {
        val timed = posts.filter { it.publishedTime != null }.groupBy { it.publishedTime }.values.map { sameMinute ->
            val fullest = sameMinute.firstOrNull { it.hasFullTitle } ?: sameMinute.first()
            fullest.copy(liked = fullest.liked ?: sameMinute.firstNotNullOfOrNull { it.liked })
        }
        val dateOnly = posts.filter { it.publishedTime == null }
        if (dateOnly.isEmpty()) return timed
        val fullest = dateOnly.filter { it.hasFullTitle }.maxByOrNull { it.occurrences }
        val broadest = dateOnly.maxBy { it.occurrences }
        if (timed.size == 1 && broadest.occurrences == 1) {
            val only = timed.single()
            val previousLike = dateOnly.singleOrNull { it.hasFullTitle && it.caption() == only.caption() }?.liked
            return listOf(only.copy(liked = only.liked ?: previousLike))
        }
        val fullCount = ((fullest?.occurrences ?: 0) - timed.size).coerceAtLeast(0)
        val unmatchedCount = (broadest.occurrences - timed.size).coerceAtLeast(0)
        return timed + List(unmatchedCount) { index ->
            val row = if (index < fullCount) checkNotNull(fullest) else broadest
            if (row.occurrences == 1) row else row.copy(liked = null)
        }
    }

    private fun ArchivedPost.matchesTruncated(partial: ArchivedPost): Boolean {
        if (date == null || date != partial.date || kind != partial.kind) return false
        if (publishedTime != null && partial.publishedTime != null && publishedTime != partial.publishedTime) return false
        val prefix = partial.caption().text.trimEnd('.').trimEnd()
        return prefix.isNotEmpty() && caption().text.startsWith(prefix)
    }

    private fun confirmedDate(value: String?, today: LocalDate): LocalDate? = value?.let {
        runCatching { LocalDate.parse(it) }.getOrNull()?.takeUnless { date -> date.isAfter(today) }
    }

    private fun minute(value: String?): String? = value?.let {
        runCatching { LocalTime.parse(it).withSecond(0).withNano(0).toString() }.getOrNull()
    }

    private data class Caption(val date: String?, val kind: String, val text: String)
    private data class Identity(val caption: Caption, val publishedTime: String?, val fullTitle: Boolean)

    @Serializable
    private data class Archive(val contacts: Map<String, List<ArchivedPost>> = emptyMap())

    @Serializable
    private data class ArchivedPost(
        val date: String?,
        val title: String,
        val kind: String,
        val liked: Boolean?,
        val publishedTime: String? = null,
        val complete: Boolean? = null,
        val occurrences: Int = 1,
    ) {
        val hasFullTitle: Boolean get() = complete ?: !caption().text.endsWith("...")

        fun caption() = Caption(date, kind, Normalizer.normalize(title, Normalizer.Form.NFKC).trim().replace(whitespace, " "))

        fun identity() = Identity(caption(), publishedTime, hasFullTitle)
    }

    private companion object {
        val whitespace = Regex("\\s+")
    }
}
