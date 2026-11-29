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
                if (date == null) null else minute(post.publishedTime), post.complete,
                mediaSource = post.mediaSource?.let(::canonicalText)?.takeIf(String::isNotEmpty))
        }.groupBy(ArchivedPost::identity)
        val clippedRows = current.values.map { it.last() }.filter { it.clippedScope() != null }
            .groupBy(ArchivedPost::clippedScope)
        for ((identity, observations) in current) {
            val latest = observations.last()
            val existing = merged[identity]
            // The capture has proved that these rows occupy distinct positions within this pass.
            // Across passes, only the maximum observed count is safe without exact posting times.
            val count = if (latest.publishedTime == null) maxOf(existing?.occurrences ?: 0, observations.size) else 1
            val seenSeparately = clippedRows[latest.clippedScope()].orEmpty()
                .filter { it.caption() != latest.caption() && latest.hasSimilarClippedHead(it) }
                .map { it.caption().text }
            merged[identity] = latest.copy(
                liked = observations.asReversed().firstNotNullOfOrNull { it.liked } ?: existing?.liked,
                occurrences = count,
                mediaSource = observations.asReversed().firstNotNullOfOrNull { it.mediaSource } ?: existing?.mediaSource,
                separateClippedTitles = existing?.separateClippedTitles.orEmpty() + seenSeparately,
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
        val completeRows = posts.filter { it.hasFullTitle }.groupBy(ArchivedPost::caption).values
            .flatMap(::reconcileTimes).groupBy { it.date to it.kind }
        val datedMedia = posts.filter { it.publishedTime != null }.mapNotNull { post ->
            post.mediaContext()?.let { it to post }
        }.groupBy({ it.first }, { it.second })
        val reconciled = linkedMapOf<Caption, MutableList<ArchivedPost>>()
        val ambiguous = mutableListOf<ArchivedPost>()
        for (post in posts) {
            val truncatedMatches = if (post.hasFullTitle) emptyList() else
                completeRows[post.date to post.kind].orEmpty().filter { it.matchesTruncated(post) }
            val matching = truncatedMatches.ifEmpty {
                post.mediaMatches(post.mediaContext()?.let(datedMedia::get).orEmpty())
            }
            when (matching.size) {
                0 -> reconciled.getOrPut(post.caption()) { mutableListOf() }.add(post)
                1 -> reconciled.getOrPut(matching.single().caption()) { mutableListOf() }.add(post)
                else -> ambiguous += post
            }
        }
        val (clipped, other) = reconciled.values.partition { it.singleOrNull()?.clippedScope() != null }
        val clippedSummary = reconcileClippedHeads(clipped.map { it.single() })
        val confirmed = other.flatMap(::reconcileTimes) + clippedSummary.counted
        // An ambiguous observation stays visible without implying another distinct post.
        val visible = confirmed + clippedSummary.uncertain + ambiguous.groupBy { it.caption() }.values.flatMap(::reconcileTimes)
        val dates = confirmed.mapNotNull { confirmedDate(it.date, today) }
        val weekStart = today.minusDays(6)
        val monthStart = today.minusDays(29)
        return WemikaMomentsReview(
            posts = visible.sortedWith(compareByDescending<ArchivedPost> { it.date }.thenByDescending { it.publishedTime })
                .map { WemikaMomentPost(it.date, it.title, it.kind, it.liked, it.publishedTime, it.hasFullTitle, it.mediaSource) },
            count7d = dates.count { !it.isBefore(weekStart) },
            count30d = dates.count { !it.isBefore(monthStart) },
            undated = visible.count { confirmedDate(it.date, today) == null },
            partial = visible.count { !it.hasFullTitle },
            confirmedCount = confirmed.size,
            countsByMonth = dates.groupingBy { YearMonth.from(it).toString() }.eachCount(),
        )
    }

    private fun reconcileClippedHeads(posts: List<ArchivedPost>): ClippedSummary {
        val counted = mutableListOf<ArchivedPost>()
        val uncertain = mutableListOf<ArchivedPost>()
        for (bucket in posts.groupBy(ArchivedPost::clippedScope).values) {
            val matches = bucket.associateWith { post -> bucket.filter { other ->
                other != post && other.caption().text !in post.separateClippedTitles &&
                    post.caption().text !in other.separateClippedTitles && post.hasSimilarClippedHead(other)
            } }
            val pending = bucket.toMutableSet()
            while (pending.isNotEmpty()) {
                val first = pending.first()
                val linked = mutableListOf(first)
                pending.remove(first)
                var next = 0
                while (next < linked.size) {
                    linked += matches.getValue(linked[next++]).filter(pending::remove)
                }

                if (linked.size <= 2) {
                    val fullest = linked.maxBy { it.clippedHead().size }
                    counted += reconcileTimes(listOf(fullest.copy(
                        occurrences = linked.maxOf { it.occurrences },
                        liked = linked.mapNotNull { it.liked }.distinct().singleOrNull(),
                        mediaSource = fullest.mediaSource ?: linked.firstNotNullOfOrNull { it.mediaSource },
                    )))
                } else {
                    // No unique pair in this cluster. Keep every caption visible and count only the known minimum.
                    val strongest = linked.maxBy { it.occurrences }
                    counted += reconcileTimes(listOf(strongest))
                    uncertain += (linked - strongest).flatMap { reconcileTimes(listOf(it)) }
                }
            }
        }
        return ClippedSummary(counted, uncertain)
    }

    private fun ArchivedPost.hasSimilarClippedHead(other: ArchivedPost): Boolean {
        if (mediaSource != null && other.mediaSource != null && mediaSource != other.mediaSource) return false
        val head = clippedHead()
        val otherHead = other.clippedHead()
        val shorter = minOf(head.size, otherHead.size)
        return shorter >= CLIPPED_PREFIX_LENGTH && (0 until shorter).count { head[it] != otherHead[it] } <= 1
    }

    /** Day-only observations can overlap timed posts. Retain the proven minimum count. */
    private fun reconcileTimes(posts: List<ArchivedPost>): List<ArchivedPost> {
        val timed = posts.filter { it.publishedTime != null }.groupBy { it.publishedTime }.values.map { sameMinute ->
            val fullest = sameMinute.firstOrNull { it.hasFullTitle } ?: sameMinute.first()
            fullest.copy(
                liked = fullest.liked ?: sameMinute.firstNotNullOfOrNull { it.liked },
                mediaSource = fullest.mediaSource ?: sameMinute.firstNotNullOfOrNull { it.mediaSource },
            )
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
        if (mediaSource != null && partial.mediaSource != null && mediaSource != partial.mediaSource) return false
        val prefix = partial.caption().text.replace(whitespace, "").trimEnd('.', '…', '⋯')
        return prefix.isNotEmpty() && caption().text.replace(whitespace, "").startsWith(prefix)
    }

    private fun ArchivedPost.mediaMatches(timed: List<ArchivedPost>): List<ArchivedPost> {
        // The caller supplies posts from the same date, kind, and nonempty media account.
        // Keep exact-caption groups and exact posting times authoritative.
        if (publishedTime != null || timed.isEmpty() || timed.any { it.caption() == caption() }) return emptyList()
        val prefix = caption().text.filter(Char::isLetterOrDigit).take(MEDIA_PREFIX_LENGTH)
        if (prefix.length < MEDIA_PREFIX_LENGTH) return emptyList()
        return timed.filter { it.caption().text.filter(Char::isLetterOrDigit).startsWith(prefix) }
            .distinctBy { it.caption() to it.publishedTime }
    }

    private fun confirmedDate(value: String?, today: LocalDate): LocalDate? = value?.let {
        runCatching { LocalDate.parse(it) }.getOrNull()?.takeUnless { date -> date.isAfter(today) }
    }

    private fun minute(value: String?): String? = value?.let {
        runCatching { LocalTime.parse(it).withSecond(0).withNano(0).toString() }.getOrNull()
    }

    private data class Caption(val date: String?, val kind: String, val text: String)
    private data class Identity(val caption: Caption, val publishedTime: String?, val fullTitle: Boolean)
    private data class MediaContext(val date: String, val kind: String, val source: String)
    private data class ClippedScope(val date: String, val kind: String, val time: String?)
    private data class ClippedSummary(val counted: List<ArchivedPost>, val uncertain: List<ArchivedPost>)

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
        val mediaSource: String? = null,
        val separateClippedTitles: Set<String> = emptySet(),
    ) {
        val hasFullTitle: Boolean get() = complete != false && !trailingEllipsis.containsMatchIn(caption().text)

        fun caption() = Caption(date, kind, canonicalText(title))

        fun identity() = Identity(caption(), publishedTime, hasFullTitle)

        fun mediaContext(): MediaContext? = if (date == null || mediaSource.isNullOrBlank()) null else MediaContext(date, kind, mediaSource)

        fun clippedScope(): ClippedScope? = if (date == null || hasFullTitle) null else ClippedScope(date, kind, publishedTime)

        fun clippedHead(): IntArray = caption().text.replace(trailingEllipsis, "").trimEnd().codePoints().toArray()
    }

    private companion object {
        const val MEDIA_PREFIX_LENGTH = 6
        const val CLIPPED_PREFIX_LENGTH = 12
        val whitespace = Regex("\\s+")
        val trailingEllipsis = Regex("(?:\\.{2,}|[…⋯‥])+$")

        fun canonicalText(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC).trim().replace(whitespace, " ")
    }
}
