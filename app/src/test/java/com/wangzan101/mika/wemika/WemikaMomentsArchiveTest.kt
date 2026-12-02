package com.wangzan101.mika.wemika

import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WemikaMomentsArchiveTest {
    @get:Rule val tmp = TemporaryFolder()
    private val clock = Clock.fixed(Instant.parse("2026-11-29T04:00:00Z"), ZoneId.of("Asia/Shanghai"))
    private val contact = "测试联系人"
    private val date = "2026-11-29"

    @Test
    fun legacyDayOnlyEvidenceDoesNotDuplicateTimedPostsOrLoseVerifiedLikesOnReplay() {
        val directory = tmp.newFolder()
        val file = File(directory, "wemika/moments.json")
        check(file.parentFile?.mkdirs() == true)
        file.writeText("""{"contacts":{"$contact":[{"date":"$date","title":"新版本上线","kind":"text","liked":true}]}}""")
        val archive = WemikaMomentsArchive(directory, clock)
        assertEquals(true, archive.review(contact)?.posts?.single()?.liked)

        val morning = WemikaMomentPost(date, "新版本上线", "text", publishedTime = "08:00")
        val promoted = archive.save(contact, listOf(morning))
        assertEquals(1, promoted.count7d)
        assertEquals(true, promoted.posts.single().liked)
        val afternoon = morning.copy(publishedTime = "14:10", liked = false)
        val split = archive.save(contact, listOf(afternoon, morning))
        assertEquals(2, split.count7d)
        assertEquals(listOf(false, null), split.posts.map { it.liked })

        archive.save(contact, listOf(morning.copy(liked = true)))
        archive.save(contact, listOf(morning))

        val restored = requireNotNull(WemikaMomentsArchive(directory, clock).review(contact))
        assertEquals(listOf("14:10", "08:00"), restored.posts.map { it.publishedTime })
        assertEquals(listOf(false, true), restored.posts.map { it.liked })
        val persisted = Json.parseToJsonElement(file.readText()).jsonObject.getValue("contacts").jsonObject
            .getValue(contact).jsonArray.map { it.jsonObject }
        assertEquals(JsonPrimitive(true), persisted.single { "publishedTime" !in it }["liked"])
    }

    @Test
    fun separateSameDayRowsAreCountedOnceAcrossOverlappingPasses() {
        val archive = WemikaMomentsArchive(tmp.newFolder(), clock)
        val a = WemikaMomentPost(date, "更新　通知", "text")
        val b = a.copy(title = "更新 通知")
        assertEquals(2, archive.save(contact, listOf(a, b)).count7d)
        assertEquals(2, archive.save(contact, listOf(b)).count7d)
        val reconciled = archive.save(contact, listOf(b.copy(publishedTime = "12:30")))
        assertEquals(2, reconciled.count7d)
        assertEquals(listOf("12:30", null), reconciled.posts.map { it.publishedTime })
        assertNull(archive.review("其他测试联系人"))
    }

    @Test
    fun countsDatedTruncationsWithoutCountingAmbiguousOverlapTwice() {
        val archive = WemikaMomentsArchive(tmp.newFolder(), clock)
        val related = WemikaMomentPost(date, "更新详情……", "link", complete = false)
        val unmatched = WemikaMomentPost(date, "独立帖…", "text", complete = false)
        val confirmed = WemikaMomentPost(date, "更新详情：维护窗口", "link", publishedTime = "09:30")
        val undated = confirmed.copy(date = null)
        val windowEdge = unmatched.copy(date = "2026-11-23", title = "周边界…")
        val lastWeek = confirmed.copy(date = "2026-11-22")
        val monthEdge = confirmed.copy(date = "2026-10-31")
        val tooOld = confirmed.copy(date = "2026-10-30")
        val future = confirmed.copy(date = "2026-12-01", title = "日期未核实")

        val first = archive.save(contact, listOf(related, unmatched, confirmed, undated, windowEdge, lastWeek, monthEdge, tooOld, future))
        assertEquals(3, first.count7d)
        assertEquals(5, first.count30d)
        assertEquals(2, first.undated)
        assertEquals(2, first.partial)

        val anotherMatch = confirmed.copy(title = "更新详情：正式上线", publishedTime = "11:30")
        val second = archive.save(contact, listOf(anotherMatch))
        assertEquals(4, second.count7d)
        assertEquals(6, second.count30d)
        assertEquals(3, second.partial)
        assertEquals(9, second.confirmedCount)
        assertEquals(mapOf("2026-11" to 5, "2026-10" to 2), second.countsByMonth)
        assertTrue(second.posts.any { it == related })
    }

    @Test
    fun clippedCaptionMatchesFullTitleDespiteSpacesAroundEmojiPlaceholders() {
        val directory = tmp.newFolder()
        val archive = WemikaMomentsArchive(directory, clock)
        val full = WemikaMomentPost(date, "团队聚会 [庆祝] [加油] 活动回顾.", "link")
        val clipped = full.copy(title = "团队聚会[庆祝] [加油]活动回顾...", complete = false)

        archive.save(contact, listOf(full))
        archive.save(contact, listOf(clipped))

        val review = requireNotNull(WemikaMomentsArchive(directory, clock).review(contact))
        assertEquals(listOf(full), review.posts)
        assertEquals(1, review.count30d)
    }

    @Test
    fun combinesListAndDetailWithDifferentCaptionsWhenMediaEvidenceIsUnique() {
        val directory = tmp.newFolder()
        val archive = WemikaMomentsArchive(directory, clock)
        val listPost = WemikaMomentPost(date, "春季活动通知🐧…", "video", complete = false)
        val detail = listPost.copy(title = "春季活动通知🎉，欢迎报名", publishedTime = "16:19", liked = true,
            complete = true, mediaSource = "测试视频号")

        archive.save(contact, listOf(listPost))
        archive.save(contact, listOf(listPost.copy(mediaSource = "测试视频号"), detail))
        archive.save(contact, listOf(detail.copy(liked = null, mediaSource = null)))

        val review = requireNotNull(WemikaMomentsArchive(directory, clock).review(contact))
        assertEquals(listOf(detail), review.posts)
        assertEquals(1, review.count7d)
        assertEquals(mapOf("2026-11" to 1), review.countsByMonth)
    }

    @Test
    fun ambiguousVideoCaptionDoesNotAddAnotherPostOrMergeKnownPostingTimes() {
        val archive = WemikaMomentsArchive(tmp.newFolder(), clock)
        val listPost = WemikaMomentPost(date, "春季活动通知🐧整理", "video", mediaSource = "测试视频号")
        val first = listPost.copy(title = "春季活动通知🎉，上午安排", publishedTime = "08:30", complete = true)
        val second = first.copy(title = "春季活动通知🌟，下午安排", publishedTime = "14:10")
        val review = archive.save(contact, listOf(listPost, first, second))
        assertEquals(listOf(first, second, listPost).toSet(), review.posts.toSet())
        assertEquals(2, review.confirmedCount)
        assertEquals(2, review.count7d)
    }

    @Test
    fun differentSourcesDaysKindsAndShortPrefixesStaySeparate() {
        val listPost = WemikaMomentPost(date, "春季活动通知🐧…", "video", complete = false, mediaSource = "测试视频号")
        val detail = listPost.copy(title = "春季活动通知🎉，上午安排", publishedTime = "08:30", complete = true)
        val nonmatches = listOf(
            detail.copy(mediaSource = null),
            detail.copy(mediaSource = "另一个测试视频号"),
            detail.copy(date = "2026-11-28"),
            detail.copy(kind = "link"),
            detail.copy(title = "春季活动报名链接"),
        )
        for (nonmatch in nonmatches) {
            val archive = WemikaMomentsArchive(tmp.newFolder(), clock)
            assertEquals(2, archive.save(contact, listOf(listPost, nonmatch)).confirmedCount)
        }
    }

    @Test
    fun clippedVideoCanMatchAUniqueTimedDetailWithTwoOcrSourceEdits() {
        val archive = WemikaMomentsArchive(tmp.newFolder(), clock)
        val listPost = WemikaMomentPost(date, "春季活动通知🐧…", "video", complete = false,
            mediaSource = "W3东海城市建设学院")
        val detail = listPost.copy(title = "春季活动通知🎉，欢迎报名", publishedTime = "16:19", liked = true,
            complete = true, mediaSource = "东海城市建研社学院")

        val matched = archive.save(contact, listOf(listPost, detail))
        assertEquals(listOf(detail), matched.posts)
        assertEquals(1, matched.confirmedCount)

        val unrelated = detail.copy(mediaSource = "西岭工业艺术研究院")
        assertEquals(2, archive.save("其他测试联系人", listOf(listPost, unrelated)).confirmedCount)
        val fullList = listPost.copy(title = "春季活动通知🐧整理", complete = true)
        assertEquals(2, archive.save("另一个测试联系人", listOf(fullList, detail)).confirmedCount)
    }

    @Test
    fun exactVideoSourceWinsAndAmbiguousOcrSourcesDoNotIncrementFrequency() {
        val archive = WemikaMomentsArchive(tmp.newFolder(), clock)
        val listPost = WemikaMomentPost(date, "春季活动通知🐧…", "video", complete = false,
            mediaSource = "W3东海城市建设学院")
        val first = listPost.copy(title = "春季活动通知🎉，上午安排", publishedTime = "09:00",
            complete = true, mediaSource = "东海城市建研社学院")
        val second = first.copy(title = "春季活动通知🌟，下午安排", publishedTime = "15:00", mediaSource = "东海城市建社学院")
        val ambiguous = archive.save(contact, listOf(listPost, first, second))
        assertEquals(listOf(listPost, first, second).toSet(), ambiguous.posts.toSet())
        assertEquals(2, ambiguous.count7d)

        val exact = first.copy(title = "春季活动通知🎈，晚上安排", publishedTime = "20:00", mediaSource = listPost.mediaSource)
        val resolved = archive.save(contact, listOf(exact))
        assertEquals(listOf(exact, second, first), resolved.posts)
        assertEquals(3, resolved.count7d)
    }

    @Test
    fun repeatedTimedVideoOcrKeepsVerifiedLikeAndSourceWithoutMergingAnotherMinute() {
        val directory = tmp.newFolder()
        val archive = WemikaMomentsArchive(directory, clock)
        val first = WemikaMomentPost(date, "春季活动新通知🐧 教师寄语", "video", publishedTime = "16:19",
            mediaSource = "东海城市建设学院")
        val repeated = first.copy(title = "春季活动新通知🎉 教师寄语现场", liked = true, mediaSource = null)
        val anotherMinute = first.copy(publishedTime = "16:20")
        archive.save(contact, listOf(first, anotherMinute))
        archive.save(contact, listOf(repeated))

        val restored = requireNotNull(WemikaMomentsArchive(directory, clock).review(contact))
        assertEquals(2, restored.confirmedCount)
        assertEquals(listOf("16:20", "16:19"), restored.posts.map { it.publishedTime })
        assertEquals(repeated.copy(mediaSource = first.mediaSource), restored.posts.last())
    }

    @Test
    fun legacyClippedLinkWithOneOcrSubstitutionUsesTheLongestTitleAndMaximumRows() {
        val directory = tmp.newFolder()
        val file = File(directory, "wemika/moments.json")
        check(file.parentFile?.mkdirs() == true)
        val longer = WemikaMomentPost(date, "2026城市轨道交通技术交流会工作简报…", "link", complete = false)
        val shorter = longer.copy(title = "2026城市軌道交通技术交流..")
        file.writeText("""{"contacts":{"$contact":[
            {"date":"$date","title":"${longer.title}","kind":"link","liked":null,"occurrences":2},
            {"date":"$date","title":"${shorter.title}","kind":"link","liked":null,"complete":true}
        ]}}""".trimIndent())
        val archive = WemikaMomentsArchive(directory, clock)
        val restored = requireNotNull(archive.review(contact))
        assertEquals(2, restored.count7d)
        assertEquals(listOf(longer, longer), restored.posts)
        val repeated = archive.save(contact, listOf(shorter))
        assertEquals(restored, repeated)
    }

    @Test
    fun clippedTitlesPreserveSeparateVisibleRowsAndDistinctPostingMinutes() {
        val archive = WemikaMomentsArchive(tmp.newFolder(), clock)
        val longer = WemikaMomentPost(date, "2026城市轨道交通技术交流会工作简报…", "link", complete = false)
        val shorter = longer.copy(title = "2026城市軌道交通技术交流..")
        assertEquals(2, archive.save(contact, listOf(longer, shorter)).count7d)
        assertEquals(2, archive.save(contact, listOf(shorter)).count7d)
        val timed = archive.save("另一个测试联系人", listOf(
            longer.copy(publishedTime = "09:00"), shorter.copy(publishedTime = "10:00"),
        ))
        assertEquals(2, timed.confirmedCount)
        assertEquals(listOf("10:00", "09:00"), timed.posts.map { it.publishedTime })
    }

    @Test
    fun clippedHeadsNeedUniqueNeighborsAndSubstantialMatchingEvidence() {
        val archive = WemikaMomentsArchive(tmp.newFolder(), clock)
        val longer = WemikaMomentPost(date, "2026城市轨道交通技术交流会工作简报…", "link", complete = false)
        val candidates = listOf(longer, longer.copy(title = "2026城市軌道交通技术交流.."),
            longer.copy(title = "2026城市轨道交通技術交流…"))
        candidates.forEach { archive.save(contact, listOf(it)) }
        val uncertain = requireNotNull(archive.review(contact))
        assertEquals(3, uncertain.posts.size)
        assertEquals(1, uncertain.count7d)
        assertEquals(mapOf("2026-11" to 1), uncertain.countsByMonth)

        val differentHead = longer.copy(title = "2026城市軌道交通技術交流…")
        archive.save("两处不同", listOf(longer))
        assertEquals(2, archive.save("两处不同", listOf(differentHead)).count7d)

        val shortHead = longer.copy(title = "2026城市軌道交通…")
        archive.save("证据过短", listOf(longer))
        assertEquals(2, archive.save("证据过短", listOf(shortHead)).count7d)
    }
}
